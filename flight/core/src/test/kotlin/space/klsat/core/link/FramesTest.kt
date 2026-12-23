package space.klsat.core.link

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FramesTest {
    private val ocf = hex("01020304")
    private val zone = 1103

    private fun channel(security: TmSecurity? = null) = TmChannel(0x0A1, { ocf }, security)

    private fun packet(size: Int, seed: Int = size): ByteArray {
        val p = Random(seed).nextBytes(size)
        hex("0001C000").copyInto(p)
        p[4] = ((size - 7) ushr 8).toByte()
        p[5] = (size - 7).toByte()
        return p
    }

    private fun fhp(f: ByteArray) = ((f[4].toInt() and 7) shl 8) or (f[5].toInt() and 0xFF)
    private fun data(f: ByteArray) = f.copyOfRange(6, 1109)

    private fun check(f: ByteArray) {
        assertEquals(1115, f.size)
        assertContentEquals(ocf, f.copyOfRange(1109, 1113))
        assertEquals(Crc16.compute(f, 0, 1113), ((f[1113].toInt() and 0xFF) shl 8) or (f[1114].toInt() and 0xFF))
    }

    @Test fun headerLayoutAndIdleFill() {
        val c = channel()
        val p = packet(20)
        assertEquals(0, c.send(1, p).size)
        val f = c.flush(1).single()
        check(f)
        // version 00, SCID 0x0A1, VC 1, OCF 1; counts 0; segment length ID 11, first header 0.
        assertContentEquals(hex("0A13 00 00 1800"), f.copyOf(6))
        assertContentEquals(p, data(f).copyOf(20))
        // Idle packet: APID 2047, unsegmented, length field 1103-20-7 = 1076 = 0x0434.
        assertContentEquals(hex("07FF C000 0434"), data(f).copyOfRange(20, 26))
        assertTrue(c.flush(1).isEmpty())
    }

    @Test fun packetsSpanFramesAndTheFirstHeaderPointerSkipsTheRest() {
        val c = channel()
        val frames = c.send(0, packet(1500)) + c.send(0, packet(30)) + c.flush(0)
        assertEquals(2, frames.size)
        assertEquals(0, fhp(frames[0]))
        assertEquals(1500 - zone, fhp(frames[1]))
        assertEquals(1, frames[1][2].toInt())
        assertEquals(1, frames[1][3].toInt())
        val long = channel().let { it.send(0, packet(3000)) }
        assertEquals(listOf(0, 0x7FF), long.map(::fhp))
    }

    @Test fun shortRemainderRunsOverIntoTheNextFrame() {
        for (left in 1..6) {
            val c = channel()
            c.send(0, packet(zone - left))
            val first = c.flush(0).single()
            assertContentEquals(hex("07FF C000 0000 55").copyOf(left), data(first).copyOfRange(zone - left, zone))
            assertTrue(c.flush(0).isEmpty())
            val next = c.send(0, packet(40)) + c.flush(0)
            assertEquals(7 - left, fhp(next.single()), "left $left")
        }
    }

    @Test fun randomPacketsComeOutWholeAndInOrder() {
        val random = Random(7)
        val c = channel()
        val sent = ArrayList<ByteArray>()
        val frames = ArrayList<ByteArray>()
        repeat(200) {
            val p = packet(7 + random.nextInt(2500), it)
            sent.add(p)
            frames += c.send(2, p)
            if (random.nextInt(4) == 0) frames += c.flush(2)
        }
        frames += c.flush(2)
        frames.forEach(::check)
        val stream = frames.fold(ByteArray(0)) { a, f -> a + data(f) }
        val got = ArrayList<ByteArray>()
        var at = 0
        while (at + 6 <= stream.size) {
            val n = 7 + (((stream[at + 4].toInt() and 0xFF) shl 8) or (stream[at + 5].toInt() and 0xFF))
            if (at + n > stream.size) break
            if (stream[at] != 7.toByte()) got.add(stream.copyOfRange(at, at + n))
            at += n
        }
        assertEquals(sent.size, got.size)
        for (i in sent.indices) assertContentEquals(sent[i], got[i])
    }

    /** The first 10 octets printed in 132.0 4.1.4.6.2; the generator runs on from frame to frame. */
    @Test fun onlyIdleDataFrame() {
        val c = channel()
        val a = c.idle()
        check(a)
        assertContentEquals(hex("0A1F 00 00 1FFE"), a.copyOf(6))
        assertContentEquals(hex("FFFFFFFF6DB6D861451F"), data(a).copyOf(10))
        val b = c.idle()
        assertEquals(1, b[3].toInt())
        assertTrue(!data(a).contentEquals(data(b)))
    }

    @Test fun dropSnapshotAndRefusals() {
        val c = channel()
        c.send(0, packet(1500))
        c.drop()
        assertTrue(c.flush(0).isEmpty())
        c.send(0, packet(20))
        val f = c.flush(0).single()
        assertEquals(0, fhp(f))
        val other = channel().also { it.restore(c.snapshot()) }
        other.send(0, packet(20))
        assertContentEquals(hex("0A11 02 02"), other.flush(0).single().copyOf(4))
        assertFailsWith<IllegalArgumentException> { c.send(7, packet(20)) }
        assertFailsWith<IllegalArgumentException> { c.send(0, ByteArray(6)) }
    }

    @Test fun securityFieldsSurroundTheDataOfSecuredChannels() {
        val security = object : TmSecurity {
            override fun headerLength(vc: Int) = if (vc == 0) 14 else 0
            override fun trailerLength(vc: Int) = if (vc == 0) 16 else 0
            override fun protect(vc: Int, primaryHeader: ByteArray, data: ByteArray): Protected {
                assertContentEquals(hex("0A11 00 00 1800"), primaryHeader)
                return Protected(ByteArray(14) { 1 }, ByteArray(data.size) { 2 }, ByteArray(16) { 3 })
            }
        }
        val c = channel(security)
        c.send(0, packet(20))
        val f = c.flush(0).single()
        check(f)
        assertContentEquals(ByteArray(14) { 1 }, f.copyOfRange(6, 20))
        assertContentEquals(ByteArray(zone - 30) { 2 }, f.copyOfRange(20, 1093))
        assertContentEquals(ByteArray(16) { 3 }, f.copyOfRange(1093, 1109))
    }

    private fun tc(header: String): ByteArray {
        val body = hex(header)
        val crc = Crc16.compute(body)
        return body + byteArrayOf((crc ushr 8).toByte(), crc.toByte())
    }

    private fun reason(bytes: ByteArray) = assertFailsWith<TcRejected> { TcFrame.decode(bytes, 0x0A1) }.reason

    @Test fun tcFrameLayout() {
        // Type-AD, SCID 0x0A1, VC 0, length 11 (C = 10), N(S) 5, unsegmented MAP 1, data AA BB CC.
        val good = tc("00A1 000A 05 C1 AABBCC")
        val f = TcFrame.decode(good + hex("555555"), 0x0A1)
        assertTrue(!f.bypass && !f.control)
        assertEquals(listOf(0, 5, 3, 1), listOf(f.vcid, f.sequence, f.segmentFlags, f.mapId))
        assertContentEquals(hex("AABBCC"), f.data)
        assertContentEquals(good.copyOf(9), f.octets)
        val secured = TcFrame.decode(tc("20A1 040D 00 C0 1122 AABB 3344"), 0x0A1) { SecurityLengths(2, 2) }
        assertContentEquals(hex("1122"), secured.securityHeader)
        assertContentEquals(hex("AABB"), secured.data)
        assertContentEquals(hex("3344"), secured.securityTrailer)
        val bc = TcFrame.decode(tc("30A1 0009 00 820007"), 0x0A1) { SecurityLengths(6, 16) }
        assertNull(bc.segmentFlags)
        assertEquals(ControlCommand.SetVr(7), ControlCommand.decode(bc.data))
        assertEquals(ControlCommand.Unlock, ControlCommand.decode(hex("00")))
        for (bad in listOf("", "01", "820107", "8200", "0000")) assertNull(ControlCommand.decode(hex(bad)))
    }

    @Test fun tcFrameRefusals() {
        val good = tc("00A1 000A 05 C1 AABBCC")
        for (n in 0 until good.size) reason(good.copyOf(n))
        assertEquals(TcReject.VERSION, reason(tc("40A1 000A 05 C1 AABBCC")))
        assertEquals(TcReject.SPACECRAFT_ID, reason(tc("00A2 000A 05 C1 AABBCC")))
        assertEquals(TcReject.HEADER, reason(tc("10A1 000A 05 C1 AABBCC")))
        assertEquals(TcReject.HEADER, reason(tc("04A1 000A 05 C1 AABBCC")))
        assertEquals(TcReject.HEADER, reason(tc("00A1 080A 05 C1 AABBCC")))
        assertEquals(TcReject.LENGTH, reason(tc("00A1 0007 05 C1")))
        assertEquals(TcReject.LENGTH, reason(tc("00A1 00FF 05 C1 AABBCC")))
        assertEquals(TcReject.CRC, reason(good.copyOf().also { it[7] = 0 }))
    }

    @Test fun segmentsJoinPerMap() {
        val r = TcReassembler(maxLength = 5)
        assertNull(r.accept(0, 0, Segment.FIRST, hex("01")))
        assertNull(r.accept(0, 1, Segment.FIRST, hex("09")))
        assertNull(r.accept(0, 0, Segment.CONTINUING, hex("02")))
        assertContentEquals(hex("010203"), r.accept(0, 0, Segment.LAST, hex("03")))
        assertContentEquals(hex("0908"), r.accept(0, 1, Segment.LAST, hex("08")))
        assertNull(r.accept(0, 0, Segment.LAST, hex("03")))
        assertNull(r.accept(0, 0, Segment.FIRST, hex("01")))
        assertContentEquals(hex("07"), r.accept(0, 0, Segment.UNSEGMENTED, hex("07")))
        assertNull(r.accept(0, 0, Segment.LAST, hex("03")))
        assertNull(r.accept(0, 0, Segment.FIRST, hex("010203")))
        assertNull(r.accept(0, 0, Segment.LAST, hex("040506")))
    }
}
