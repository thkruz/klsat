package space.klsat.core.link

import space.klsat.core.*
import space.klsat.core.files.Condition
import space.klsat.core.files.Pdu
import space.klsat.core.files.PduBody
import space.klsat.core.files.TestReceiver
import java.nio.ByteBuffer
import kotlin.test.*

/** Pictures through the whole core: GET_IMAGE, CADUs down, CLTUs up. */
class PictureTransferTest {
    private val radio = RadioSpec(437e6, 1.0, 40_000.0, 6.0, 435e6, 600.0, 9600.0, 11.0, 1.0, listOf(AntennaSpec(listOf(0.0, 0.0, -1.0), 2.0, 90.0, -10.0)))
    private val withFiles = "1,\"files\":1"

    private class Station(val r: LinkRig) {
        val receivers = LinkedHashMap<Long, TestReceiver>()
        /** Sequence numbers in the order their PDUs arrived. */
        val order = ArrayList<Long>()
        val bodies = ArrayList<PduBody>()
        var lost: (Pdu) -> Boolean = { false }
        /** The ground hears and says nothing while false. */
        var listening = true
        private var seen = r.ground.packets.size

        fun step(ms: Long) {
            repeat((ms / 50).toInt()) {
                r.step(50)
                while (seen < r.ground.packets.size) {
                    val at = seen++
                    val bytes = (r.ground.packets[at].packet as? Packet.FilePdu ?: continue).pdu
                    assertEquals(2, r.ground.channels[at])
                    val pdu = assertNotNull(Pdu.decode(bytes))
                    order.add(pdu.header.sequence); bodies.add(pdu.body)
                    if (listening && !lost(pdu)) receivers.getOrPut(pdu.header.sequence) { TestReceiver() }.receive(bytes)
                }
                if (listening) for (receiver in receivers.values) {
                    while (true) up(receiver.nextPdu(r.clock.mono) ?: break)
                }
            }
        }

        private fun up(pdu: ByteArray) = r.send(r.ground.ad(PacketCodec.encode(Packet.FilePdu(pdu, fromGround = true), 0)))

        fun getImage(imageId: Int, vararg ranges: Byte): Long {
            r.send(r.ground.ad(r.packet(Opcode.GET_IMAGE, 0, imageId.toByte(), *ranges)))
            return r.lastId.also { step(50) }
        }

        /** The transaction number in `completed`. */
        fun number(id: Long): Long {
            val answers = r.answers(r.ground.packets, id)
            assertEquals(listOf(Stage.ACCEPTED, Stage.COMPLETED), answers.map { it.stage })
            val payload = ByteBuffer.wrap(answers.last().payload)
            assertEquals(8, payload.capacity())
            payload.short
            assertEquals(0, payload.short.toInt())
            return payload.int.toLong() and 0xFFFF_FFFFL
        }
    }

    private fun station(rig: LinkRig, link: String = withFiles): Station {
        rig.connect(link); rig.step(200)
        return Station(rig)
    }

    private fun picture(size: Int) = ByteArray(size) { (it * 31 + it / 251).toByte() }

    private fun Station.done(number: Long, data: ByteArray) {
        val receiver = assertNotNull(receivers[number])
        assertTrue(receiver.complete, "transaction $number complete")
        assertContentEquals(data, receiver.data)
    }

    private fun Station.ended(number: Long) = r.log.any { "transaction $number: COMPLETED" in it }

    @Test
    fun aPictureArrivesWholeWithItsNameAndNote() {
        val camera = FakeCamera(size = 50_000); val store = MemoryImageStore()
        val s = station(LinkRig(camera = camera, store = store))
        assertTrue(""""files":{"version":1,"entity":161}""" in s.r.texts.first { "hello" in it })
        s.r.core.onText(scheduleJson(rate = 60)); s.step(100)
        s.r.command(Opcode.SET_MODE, 1); s.r.command(Opcode.CAPTURE); s.step(500)
        val image = store.list().single()
        val number = s.number(s.getImage(image.id))
        s.step(3000)
        val data = assertNotNull(store.load(image.id))
        s.done(number, data)
        assertTrue(s.ended(number))
        val meta = assertNotNull(s.receivers.getValue(number).metadata)
        assertEquals("images/${image.id}.jpg", String(meta.sourceName))
        assertEquals("images/${image.id}.jpg", String(meta.destinationName))
        val note = meta.options.single()
        assertEquals(2, note.type); assertEquals(24, note.value.size)
        val b = ByteBuffer.wrap(note.value)
        assertEquals("KLIM", String(ByteArray(4).also { b.get(it) }))
        assertEquals(image.capturedUtcMs, b.long)
        val mission = b.long
        // The schedule's clock runs from its own start, 60 times faster.
        assertTrue(mission > 1_797_638_400_000L && mission != image.capturedUtcMs, "$mission")
        assertEquals(image.crc32.toInt(), b.int)
        assertTrue(s.r.ground.packets.none { it.packet is Packet.ImageChunk })
    }

    @Test
    fun lostPdusAreAskedForAgain() {
        val store = MemoryImageStore(); val data = picture(20_000); val id = store.save(data, 5)
        val s = station(LinkRig(store = store))
        var metadata = 1; var files = 0
        s.lost = { pdu ->
            when (pdu.body) {
                is PduBody.Metadata -> metadata-- > 0
                is PduBody.FileData -> (files++).let { it == 2 || it == 7 || it == 19 }
                else -> false
            }
        }
        val number = s.number(s.getImage(id))
        s.step(12_000)
        s.done(number, data)
        assertTrue(s.ended(number))
        assertEquals(23, s.bodies.count { it is PduBody.FileData })
        assertEquals(2, s.bodies.count { it is PduBody.Metadata })
    }

    @Test
    fun lossOfContactAndOfTheConnectionFreezesAndContactGoesOn() {
        val store = MemoryImageStore(); val data = picture(50_000); val id = store.save(data, 5)
        val s = station(LinkRig(store = store, config = FlightConfig(radio = radio)))
        s.r.core.onText(scheduleJson(events = """{"tS":3,"kind":"LOS"},{"tS":800,"kind":"AOS"}""")); s.step(100)
        val number = s.number(s.getImage(id))
        s.step(3500)
        val before = s.order.size
        assertTrue(before in 1..30, "paced at the bit rate: $before")
        s.r.ground.forgetParts() // what was in the open frame is gone with the transmitter
        // Longer than the inactivity limit.
        s.step(700_000)
        assertEquals(before, s.order.size, "silent out of contact")
        s.step(98_000)
        assertTrue(s.order.size > before)

        // A closed connection, and then a ground that takes no files.
        s.r.disconnect(); s.r.step(700_000)
        s.r.ground.forgetParts(); s.r.ground.gaps = true
        s.r.connect(); s.step(2000)
        val held = s.order.size
        s.step(2000)
        assertEquals(held, s.order.size)
        s.r.disconnect(); s.r.ground.forgetParts(); s.r.connect(withFiles)
        s.step(40_000)
        s.done(number, data)
        assertTrue(s.ended(number))
    }

    @Test
    fun aRepeatedRequestGivesTheSameTransactionAndTwoPicturesTakeTurns() {
        val store = MemoryImageStore()
        val pictures = (1..5).map { picture(8000 + it) }.map { store.save(it, 5) to it }
        val s = station(LinkRig(store = store))
        s.listening = false
        val (one, first) = pictures[0]; val (two, second) = pictures[1]
        val id = s.getImage(one); val a = s.number(id)
        val b = s.number(s.getImage(two))
        assertEquals(a, s.number(s.getImage(one)))
        assertNotEquals(a, b)
        // The same command id again replays the answer.
        s.r.send(s.r.ground.ad(s.r.packet(Opcode.GET_IMAGE, 0, one.toByte(), id = id))); s.step(50)
        assertEquals(Reason.DUPLICATE, s.r.answers(s.r.ground.packets, id).last().reason)
        s.getImage(pictures[2].first); s.getImage(pictures[3].first)
        val fifth = s.getImage(pictures[4].first)
        assertEquals(listOf(Reason.BUSY), s.r.answers(s.r.ground.packets, fifth).map { it.reason })

        // Nothing was heard: the EOFs are repeated, and the NAK brings the rest.
        s.listening = true
        s.step(30_000)
        s.done(a, first); s.done(b, second)
        assertTrue(s.order.zipWithNext().count { (x, y) -> x != y } > 4, "interleaved")
    }

    @Test
    fun withoutTheAnswerOrWithRangesTheChunksGoAsBefore() {
        val store = MemoryImageStore(); val id = store.save(picture(9000), 5)
        for ((link, ranges) in listOf("1" to byteArrayOf(), withFiles to byteArrayOf(0, 0, 0, 2))) {
            val s = station(LinkRig(store = store), link)
            val command = s.getImage(id, *ranges)
            s.step(500)
            assertEquals(listOf(Stage.ACCEPTED, Stage.COMPLETED), s.r.answers(s.r.ground.packets, command).map { it.stage })
            assertContentEquals(byteArrayOf(0, id.toByte(), 0, 3), s.r.answers(s.r.ground.packets, command).last().payload)
            assertEquals(if (ranges.isEmpty()) 3 else 2, s.r.ground.packets.count { it.packet is Packet.ImageChunk })
            assertTrue(s.order.isEmpty())
        }
    }

    @Test
    fun theTransactionNumberGoesOnAfterARestartAndMustBeStored() {
        val disk = MemoryKeyValueStore()
        var full = false
        val kv = object : KeyValueStore {
            override fun getString(key: String) = disk.getString(key)
            override fun putString(key: String, value: String) {
                if (full && key == "cfdpTransaction") throw java.io.IOException("full") else disk.putString(key, value)
            }
        }
        val store = MemoryImageStore(); val id = store.save(picture(100), 5)
        val first = station(LinkRig(kv, store = store))
        assertEquals(1L, first.number(first.getImage(id)))
        first.r.disconnect()
        val g = first.r.ground.also { it.forgetParts(); it.gaps = true }
        val second = station(LinkRig(kv, store = store, ground = g))
        second.r.send(g.unlock()); second.step(50)
        full = true
        val refused = second.getImage(id)
        assertEquals(listOf(Stage.ACCEPTED, Stage.REJECTED), second.r.answers(g.packets, refused).map { it.stage })
        full = false
        assertEquals(2L, second.number(second.getImage(id)))
    }

    @Test
    fun aGapGivesNoTransmitCredit() {
        val store = MemoryImageStore(); val id = store.save(picture(900_000), 5)
        val s = station(LinkRig(store = store, config = FlightConfig(radio = radio)))
        s.r.core.onText(scheduleJson(events = """{"tS":10,"kind":"LOS"},{"tS":600,"kind":"AOS"}""")); s.step(100)
        // File PDUs, not frames: at AOS the recorder sends what it kept as well.
        fun seconds(n: Int) = List(n) { val before = s.order.size; s.step(1000); s.order.size - before }
        s.getImage(id); s.step(2000)
        val steady = seconds(3).max()
        assertTrue(steady > 0)

        // Through the loss of signal to the last second before contact.
        s.step(4000); s.r.ground.forgetParts(); s.r.ground.gaps = true
        s.step(585_000)
        var afterAos = seconds(12)
        assertTrue(afterAos.sum() > 0 && afterAos.all { it <= steady + 1 }, "after AOS $afterAos, steady $steady")

        s.r.disconnect(); s.r.step(100_000)
        s.r.ground.forgetParts(); s.r.connect(withFiles)
        afterAos = seconds(5)
        assertTrue(afterAos.sum() > 0 && afterAos.all { it <= steady + 1 }, "after a reconnect $afterAos, steady $steady")

        // And a reconnect with no tick while the connection is closed.
        s.r.disconnect(); s.r.clock.mono += 100_000
        s.r.ground.forgetParts(); s.r.connect(withFiles)
        afterAos = seconds(5)
        assertTrue(afterAos.all { it <= steady + 1 }, "after a silent reconnect $afterAos, steady $steady")
    }

    @Test
    fun aCanceledPictureCanBeAskedForAgain() {
        val store = MemoryImageStore(); val data = picture(3000); val id = store.save(data, 5)
        val s = station(LinkRig(store = store)); s.listening = false
        val first = s.number(s.getImage(id)); s.step(602_000)
        assertEquals(Condition.ACK_LIMIT, (s.bodies.last() as PduBody.Eof).condition)
        val again = s.number(s.getImage(id))
        assertNotEquals(first, again)
        s.listening = true; s.step(20_000)
        s.done(again, data)
        assertTrue(s.ended(again))
    }

    @Test
    fun chunksAskedForDoNotHoldAFileTransferUp() {
        val store = MemoryImageStore()
        val file = store.save(picture(200_000), 5); val chunks = store.save(picture(40_000), 5)
        val s = station(LinkRig(store = store, config = FlightConfig(radio = radio)))
        // Paced only in a mission.
        s.r.core.onText(scheduleJson(events = """{"tS":5000,"kind":"LOS"}""")); s.step(100)
        val number = s.number(s.getImage(file))
        s.step(1000)
        assertTrue(!s.ended(number))
        val from = s.r.ground.packets.size
        s.getImage(chunks, 0, 0, 0, 10)
        s.step(60_000)
        val kinds = s.r.ground.packets.drop(from).mapNotNull {
            when (it.packet) { is Packet.ImageChunk -> 'c'; is Packet.FilePdu -> 'f'; else -> null }
        }.joinToString("")
        assertEquals(10, kinds.count { it == 'c' }, kinds)
        // While chunks go, a file PDU goes with each.
        assertTrue("cc" !in kinds.substring(kinds.indexOf('c'), kinds.lastIndexOf('c') + 1), kinds)
        assertTrue(s.ended(number))
    }

    @Test
    fun apid13HasNoSecondaryHeader() {
        val bytes = PacketCodec.encode(Packet.FilePdu(byteArrayOf(1, 2, 3), fromGround = true), 5)
        assertContentEquals(byteArrayOf(0x10, 13, 0xC0.toByte(), 5, 0, 2, 1, 2, 3), bytes)
        assertEquals(Decoded(5, Packet.FilePdu(byteArrayOf(1, 2, 3), true)), PacketCodec.decode(bytes))
        assertFailsWith<PacketException> { PacketCodec.decode(bytes.copyOf(8)) }
    }
}
