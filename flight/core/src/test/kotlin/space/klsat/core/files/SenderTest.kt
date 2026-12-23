package space.klsat.core.files

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class SenderTest {
    private val config = SenderConfig(segmentSize = 100)
    private val picture = Random(1).nextBytes(350)

    private fun sender(data: ByteArray = picture, acknowledged: Boolean = true, config: SenderConfig = this.config) =
        Sender(0xA1, 1, 7, "images/1.jpg", "images/1.jpg", BytesSource(data), acknowledged = acknowledged, config = config)

    private fun reply(body: PduBody, sequence: Long = 7) = Pdu(PduHeader(0xA1, sequence, 1, toSender = true), body).encode()
    private fun ackEof(condition: Int = 0) = reply(PduBody.Ack(Directive.EOF, condition, TransactionStatus.ACTIVE))
    private fun done(sequence: Long = 7) = reply(PduBody.Finished(Condition.NO_ERROR, false, 2), sequence)
    private fun body(bytes: ByteArray?) = assertNotNull(Pdu.decode(assertNotNull(bytes))).body

    private fun drain(s: Sender, nowMs: Long) = generateSequence { s.nextPdu(nowMs) }.map { body(it) }.toList()

    @Test
    fun lossyLink() {
        var completed = 0
        val seeds = 300
        for (seed in 0 until seeds) {
            val random = Random(seed)
            val data = random.nextBytes(random.nextInt(0, 4000))
            val crc = seed % 2 == 0
            val s = sender(data, config = SenderConfig(segmentSize = random.nextInt(32, 200), crc = crc, maxResendRanges = 4))
            val r = TestReceiver(crc)
            // Each PDU is dropped, or arrives up to 500 ms late and so out of order, and now and then twice.
            val down = ArrayList<Pair<Long, ByteArray>>()
            val up = ArrayList<Pair<Long, ByteArray>>()
            fun carry(link: ArrayList<Pair<Long, ByteArray>>, bytes: ByteArray?, t: Long) {
                if (bytes == null || random.nextDouble() < 0.2) return
                repeat(if (random.nextDouble() < 0.05) 2 else 1) { link.add(t + 100 * random.nextInt(0, 6) to bytes) }
            }
            var t = 0L
            var frozen = 0
            while (!s.state.ended && t < 3_000_000) {
                t += 100
                if (frozen > 0) {
                    if (--frozen == 0) s.thaw(t)
                    continue
                }
                if (random.nextInt(500) == 0) {
                    frozen = random.nextInt(1, 10_000)
                    s.freeze(t)
                    continue
                }
                carry(down, s.nextPdu(t), t)
                down.filter { it.first <= t }.forEach { r.receive(it.second) }
                down.removeAll { it.first <= t }
                carry(up, r.nextPdu(t), t)
                up.filter { it.first <= t }.forEach { s.receive(it.second, t) }
                up.removeAll { it.first <= t }
                assertTrue(s.pendingRanges <= 4)
            }
            assertTrue(s.state.ended, "seed $seed did not end")
            if (s.state == SenderState.COMPLETED) {
                completed++
                assertContentEquals(data, r.data, "seed $seed")
                assertTrue(r.complete)
            }
        }
        assertTrue(completed >= seeds - 6, "$completed of $seeds")
    }

    @Test
    fun positiveAckLimitCancelsThenAbandons() {
        val s = sender(config = config.copy(ackLimit = 5))
        s.tick(0)
        drain(s, 0)
        val repeats = ArrayList<Pair<Long, Int>>()
        for (t in 1_000L..80_000 step 1_000) s.nextPdu(t)?.let { repeats.add(t to (body(it) as PduBody.Eof).condition) }
        assertEquals((1..5).map { it * 5_000L to 0 } + (6..11).map { it * 5_000L to 1 }, repeats)
        assertEquals(SenderState.ABANDONED, s.state)
        assertEquals(Condition.ACK_LIMIT, s.condition)
    }

    @Test
    fun aFadeOfTheDownlinkAloneDoesNotEndTheTransfer() {
        val s = sender()
        s.tick(0)
        drain(s, 0) // nothing of it arrives, and the craft cannot know
        for (t in 1_000L..300_000 step 1_000) s.nextPdu(t)
        assertEquals(SenderState.WAITING, s.state)
        s.receive(ackEof(), 300_000)
        s.receive(done(), 301_000)
        assertEquals(SenderState.COMPLETED, s.state)
    }

    @Test
    fun inactivityCountsOnlyTimeInContact() {
        val s = sender()
        s.tick(0)
        drain(s, 0)
        s.receive(ackEof(), 0)
        s.freeze(100_000)
        assertNull(s.nextPdu(5_000_000))
        s.thaw(5_000_000)
        s.tick(5_499_999)
        assertEquals(SenderState.WAITING, s.state)
        // First the EOF once more.
        assertEquals(Condition.NO_ERROR, (body(s.nextPdu(5_500_000)) as PduBody.Eof).condition)
        val eof = body(s.nextPdu(6_100_000)) as PduBody.Eof
        assertEquals(Condition.INACTIVITY, eof.condition)
        assertEquals(350, eof.fileSize)
        s.receive(ackEof(Condition.INACTIVITY), 6_100_000)
        assertEquals(SenderState.FAILED, s.state)
    }

    @Test
    fun cancelSendsProgressAndItsChecksum() {
        val s = sender()
        s.tick(0)
        s.nextPdu(0)
        s.nextPdu(0)
        s.cancel(0)
        val eof = body(s.nextPdu(0)) as PduBody.Eof
        assertEquals(Condition.CANCEL_REQUEST, eof.condition)
        assertEquals(100, eof.fileSize)
        assertEquals(ModularChecksum().also { it.add(0, picture, 0, 100) }.value, eof.checksum)
        assertEquals(0xA1, eof.faultLocation)
        assertNull(s.nextPdu(1))
        // An ACK of another EOF does not count; a Finished is acknowledged and changes nothing.
        s.receive(ackEof(), 1)
        s.receive(done(), 1)
        assertTrue(body(s.nextPdu(1)) is PduBody.Ack)
        assertEquals(SenderState.CANCELING, s.state)
        s.receive(ackEof(Condition.CANCEL_REQUEST), 2)
        assertEquals(SenderState.CANCELED, s.state)
    }

    @Test
    fun suspendStopsDataAndTimersButNotAcknowledgments() {
        val s = sender()
        s.tick(0)
        drain(s, 0)
        s.suspend(1_000)
        assertNull(s.nextPdu(100_000))
        s.resume(100_000)
        assertNull(s.nextPdu(103_999))
        assertTrue(body(s.nextPdu(104_000)) is PduBody.Eof)
        s.suspend(104_000)
        s.receive(done(), 104_000)
        assertEquals(TransactionStatus.ACTIVE, (body(s.nextPdu(104_000)) as PduBody.Ack).status)
        assertEquals(SenderState.COMPLETED, s.state)
        s.receive(done(), 105_000)
        assertEquals(TransactionStatus.TERMINATED, (body(s.nextPdu(105_000)) as PduBody.Ack).status)
        assertNull(s.nextPdu(200_000))
    }

    @Test
    fun repeatsTakeTurnsWithNewDataMergedAndOnlyForWhatWasSent() {
        val s = sender()
        s.tick(0)
        s.nextPdu(0)
        s.nextPdu(0)
        s.nextPdu(0)
        val wanted = listOf(SegmentRequest(50, 100), SegmentRequest(0, 60), SegmentRequest(150, 900), SegmentRequest(0, 0))
        repeat(3) { s.receive(reply(PduBody.Nak(0, 900, wanted)), 0) }
        assertEquals(2, s.pendingRanges)
        val out = drain(s, 0).map { if (it is PduBody.FileData) "${it.offset}+${it.length}" else it.javaClass.simpleName }
        assertEquals(listOf("Metadata", "0+100", "200+100", "150+50", "300+50", "Eof"), out)
    }

    @Test
    fun aNakListIsMergedInWhateverOrderItComes() {
        val s = sender(ByteArray(1_000_000), config = SenderConfig(segmentSize = 1000))
        s.tick(0)
        drain(s, 0)
        // 600 gaps, highest first, each in two halves that touch.
        val gaps = (599 downTo 0).flatMap { listOf(SegmentRequest(it * 1000L + 100, it * 1000L + 200), SegmentRequest(it * 1000L, it * 1000L + 100)) }
        s.receive(reply(PduBody.Nak(0, 1_000_000, gaps)), 0)
        assertEquals(600, s.pendingRanges)
        assertEquals(List(600) { it * 1000L }, drain(s, 0).map { (it as PduBody.FileData).offset })
    }

    @Test
    fun aReceiverThatOnlyAsksAgainIsFaulted() {
        val s = sender(config = SenderConfig(segmentSize = 100, repeatFiles = 2, repeatFloor = 1000))
        s.tick(0)
        drain(s, 0)
        var octets = 0
        var t = 0L
        var eof: PduBody.Eof? = null
        while (eof == null) {
            t += 1000
            s.receive(reply(PduBody.Nak(0, 350, listOf(SegmentRequest(0, 350)))), t)
            for (body in drain(s, t)) if (body is PduBody.FileData) octets += body.length else eof = body as PduBody.Eof
            assertTrue(t < 100_000)
        }
        assertEquals(Condition.NAK_LIMIT, eof.condition)
        assertTrue(octets in 1700..1800, "$octets")
        assertEquals(SenderState.CANCELING, s.state)
    }

    @Test
    fun theLimitOnRepeatsDoesNotStopUnsentData() {
        val s = sender(config = SenderConfig(segmentSize = 100, repeatFiles = 0, repeatFloor = 0))
        s.tick(0)
        s.nextPdu(0)
        s.nextPdu(0)
        // Asked for again before every PDU, the new data still goes, every other time.
        val out = List(6) { s.receive(reply(PduBody.Nak(0, 100, listOf(SegmentRequest(0, 100)))), 0); body(s.nextPdu(0)) }
        assertEquals(listOf(0L, 100, 0, 200, 0, 300), out.map { (it as PduBody.FileData).offset })
    }

    @Test
    fun aSilentReceiverGetsTheEofOnceMoreBeforeTheFault() {
        val s = sender()
        s.tick(0)
        drain(s, 0)
        s.receive(ackEof(), 0)
        assertNull(s.nextPdu(599_999))
        assertEquals(Condition.NO_ERROR, (body(s.nextPdu(600_000)) as PduBody.Eof).condition)
        // No ACK is waited for.
        assertNull(s.nextPdu(1_199_999))
        assertEquals(SenderState.WAITING, s.state)
        assertEquals(Condition.INACTIVITY, (body(s.nextPdu(1_200_000)) as PduBody.Eof).condition)
        assertEquals(SenderState.CANCELING, s.state)
    }

    @Test
    fun aCancelingTransactionKeepsItsPlaceButSendsTheNameNoMore() {
        var number = 0L
        val entity = SenderEntity(0xA1, { ++number }, config)
        fun start(name: String) = entity.start(1, name, name, BytesSource(picture), 0)
        val one = assertNotNull(start("1"))
        one.cancel(0)
        assertNull(entity.find("1"))
        val again = assertNotNull(start("1"))
        assertEquals(2, again.sequence)
        assertSame(again, entity.find("1"))
        for (name in listOf("2", "3")) assertNotNull(start(name))
        assertNull(start("4"))
    }

    @Test
    fun hostileInputIsBounded() {
        val s = sender(ByteArray(1_000_000), config = SenderConfig())
        s.tick(0)
        repeat(1000) { s.nextPdu(0) }
        val many = List(8000) { SegmentRequest(it * 4L, it * 4L + 1) }
        s.receive(reply(PduBody.Nak(0, 1_000_000, many)), 0)
        assertEquals(1024, s.pendingRanges)

        val random = Random(2)
        val samples = listOf(done(), ackEof(), reply(PduBody.Nak(0, 9, listOf(SegmentRequest(1, 5)))), reply(PduBody.KeepAlive(3)))
        val entity = SenderEntity(0xA1, { 7 })
        entity.start(1, "a", "b", BytesSource(picture), 0)
        repeat(100_000) {
            val bytes = if (it % 2 == 0) random.nextBytes(random.nextInt(0, 60)) else samples[random.nextInt(samples.size)].copyOf()
            if (it % 2 != 0) repeat(random.nextInt(1, 4)) { _ -> bytes[random.nextInt(bytes.size)] = random.nextInt().toByte() }
            if (bytes.size > 4 && it % 4 == 0) {
                bytes[0] = 0x28
                bytes[1] = 0
                bytes[2] = (bytes.size - 12).coerceAtLeast(0).toByte()
                bytes[3] = 0x13
            }
            Pdu.decode(bytes)
            entity.receive(bytes, it.toLong())
            entity.nextPdu(it.toLong())
        }
    }

    @Test
    fun aFileThatCannotBeReadIsAFilestoreRejectionAndTheOthersGoOn() {
        fun source(read: (Int) -> Int) = object : FileSource {
            override val size = 350
            override fun read(offset: Int, into: ByteArray, at: Int, length: Int) = if (offset == 0) length else read(length)
        }
        for (bad in listOf(source { throw java.io.IOException("gone") }, source { it - 1 })) {
            var number = 0L
            val entity = SenderEntity(0xA1, { ++number }, config)
            val broken = assertNotNull(entity.start(1, "a", "a", bad, 0))
            val good = assertNotNull(entity.start(1, "b", "b", BytesSource(picture), 0))
            val out = generateSequence { entity.nextPdu(0) }.map { assertNotNull(Pdu.decode(it)) }.toList()
            val eof = out.filter { it.header.sequence == 1L }.map { it.body }.filterIsInstance<PduBody.Eof>().single()
            assertEquals(Condition.FILESTORE_REJECTION, eof.condition)
            assertEquals(100L, eof.fileSize)
            assertEquals(Condition.FILESTORE_REJECTION, broken.condition)
            assertEquals(SenderState.CANCELING, broken.state)
            assertEquals(SenderState.WAITING, good.state)
            assertEquals(4, out.count { it.header.sequence == 2L && it.body is PduBody.FileData })
            entity.receive(reply(PduBody.Ack(Directive.EOF, Condition.FILESTORE_REJECTION, TransactionStatus.ACTIVE), 1), 0)
            assertEquals(SenderState.FAILED, broken.state)
        }
    }

    @Test
    fun classOneEndsWithItsEof() {
        val s = sender(acknowledged = false)
        s.tick(0)
        val out = drain(s, 0)
        assertEquals(6, out.size)
        assertEquals(SenderState.COMPLETED, s.state)
    }

    @Test
    fun entityTakesTurnsAndAnswersLatePdus() {
        var number = 0L
        val entity = SenderEntity(0xA1, { ++number }, config)
        fun start(name: String) = entity.start(1, name, name, BytesSource(picture), 0)
        val one = assertNotNull(start("1"))
        assertSame(one, start("1"))
        assertSame(one, entity.find("1"))
        for (name in listOf("2", "3", "4")) assertNotNull(start(name))
        assertNull(start("5"))
        assertEquals(4, number)
        val order = List(8) { assertNotNull(Pdu.decode(assertNotNull(entity.nextPdu(0)))).header.sequence }
        assertEquals(listOf(1L, 2, 3, 4, 1, 2, 3, 4), order)

        entity.freeze(0)
        assertNull(entity.nextPdu(1))
        entity.thaw(2)

        assertTrue(entity.receive(done(2), 2))
        assertEquals(listOf("2"), entity.takeEnded().map { it.sourceName })
        assertNull(entity.find("2"))
        assertEquals(TransactionStatus.ACTIVE, (body(entity.nextPdu(2)) as PduBody.Ack).status)
        assertNotNull(start("5"))
        assertTrue(entity.receive(done(2), 3))
        assertEquals(TransactionStatus.TERMINATED, (body(entity.nextPdu(3)) as PduBody.Ack).status)
        assertTrue(entity.receive(done(99), 3))
        assertEquals(TransactionStatus.UNDEFINED, (body(entity.nextPdu(3)) as PduBody.Ack).status)
        assertFalse(entity.receive(ackEof(), 3))
    }
}
