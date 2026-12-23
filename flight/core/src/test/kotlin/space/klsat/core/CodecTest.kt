package space.klsat.core

import java.io.File
import kotlin.test.*

class CodecTest {
    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
    private fun unhex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    private val ch = List(6) { ChannelReading(it.toFloat(), 2.5f, Float.NaN, it % 3, it % 4, it % 3, 1234L + it) }

    @Test fun pingFixture() {
        val bytes = PacketCodec.encode(Packet.Command(1_797_638_400_000L, 1, Opcode.PING), 0)
        assertEquals("1805c000000c000001a28b9928000000000101", hex(bytes))
        val d = PacketCodec.decode(bytes)
        assertEquals(0, d.sequence)
        assertEquals(Packet.Command(1_797_638_400_000L, 1, 1), d.packet)
    }

    @Test fun roundTripEveryKind() {
        val packets = listOf(
            Packet.Housekeeping(1_797_638_400_123L, true, 1, 4_000_000_000L, 2, 3, 1, ch, 5, 65535, 2, 600, 65535),
            Packet.Attitude(1_797_638_400_123L, false, 0.1f, -0.2f, 0.3f, 0.9f, 2, 1, 70000),
            Packet.Sensors(1_797_638_400_123L, true, 12000.5f, 1013.25f, 5f, listOf(0.25f, -0.5f, 9.75f), listOf(0.0625f, -0.03125f, 0.125f), listOf(22.5f, 4.25f, -42f), 1, 180),
            Packet.Sensors(1_797_638_400_124L, false, Float.NaN, Float.NaN, Float.NaN, List(3) { Float.NaN }, List(3) { Float.NaN }, List(3) { Float.NaN }, 2, 0),
            Packet.Command(1_797_638_400_123L, 4_000_000_001L, Opcode.SET_OVERRIDE, byteArrayOf(1, 2, 3, 4, 5, 6, 7)),
            Packet.ImageChunk(1_797_638_400_123L, false, 7, 2, 3, 10000, 0xDEADBEEFL, ByteArray(4096) { it.toByte() }),
            Packet.Verification(1_797_638_400_123L, false, 9, Stage.COMPLETED, Reason.DUPLICATE, byteArrayOf(1, 2, 3)),
        )
        for (p in packets) {
            val bytes = PacketCodec.encode(p, 77)
            val d = PacketCodec.decode(bytes)
            assertEquals(77, d.sequence)
            assertEquals(p, d.packet)
            assertContentEquals(bytes, PacketCodec.encode(d.packet, d.sequence))
        }
    }

    @Test fun sensorsLayoutIs53BytesAfterSecondaryHeader() {
        val b = PacketCodec.encode(Packet.Sensors(0, false, 1f, 2f, 3f, listOf(4f, 5f, 6f), listOf(7f, 8f, 9f), listOf(10f, 11f, 12f), 1, 7), 3)
        assertEquals(6 + 9 + 53, b.size)
        assertEquals(2, ((b[0].toInt() and 0x07) shl 8) or (b[1].toInt() and 0xFF))   // APID 2
        assertEquals(1.0f, java.nio.ByteBuffer.wrap(b, 15, 4).float)                 // lightLux first
        assertEquals(12.0f, java.nio.ByteBuffer.wrap(b, 15 + 44, 4).float)           // mag z last float
        assertFailsWith<PacketException> { PacketCodec.decode(b.copyOf(b.size - 1).also { it[5] = (it[5] - 1).toByte() }) }
    }

    @Test fun sequenceCountersWrap() {
        val c = SequenceCounters()
        repeat(16383) { c.next(1) }
        assertEquals(16383, c.next(1))
        assertEquals(0, c.next(1))
        assertEquals(0, c.next(3))
        val b = PacketCodec.encode(Packet.Command(0, 1, 1), 16384 + 5)
        assertEquals(5, PacketCodec.decode(b).sequence)
    }

    @Test fun rejections() {
        val good = PacketCodec.encode(Packet.Command(0, 1, 1), 0)
        fun bad(b: ByteArray) = assertFailsWith<PacketException> { PacketCodec.decode(b) }
        bad(ByteArray(0)); bad(good.copyOf(5))
        bad(good.copyOf(good.size - 1))                       // truncated, length mismatch
        bad(good + byteArrayOf(0))                            // too long
        bad(good.clone().also { it[0] = (it[0].toInt() or 0x20).toByte() })      // version 1
        bad(good.clone().also { it[0] = (it[0].toInt() and 0xF7).toByte() })     // no secondary header
        bad(good.clone().also { it[1] = 0x77 })                                  // unknown APID
        // layout too short but length field consistent
        val short = PacketCodec.encode(Packet.Verification(0, false, 1, 1, 0), 0)
        val cut = short.copyOf(short.size - 2).also { it[5] = (it[5] - 2).toByte() }
        bad(cut)
    }

    @Test fun housekeepingTakesSixChannelsFromOldLogsAndSevenNow() {
        val seven = List(7) { ChannelReading(it.toFloat(), 2.5f, 3f, 2, 1, 0, 0) }
        val v2 = PacketCodec.encode(Packet.Housekeeping(1_797_638_400_123L, false, 1, 5, 1, 2, 0, seven, 0, 0, 0, 0, 1), 3)
        val v1 = PacketCodec.encode(Packet.Housekeeping(1_797_638_400_123L, false, 1, 5, 1, 2, 0, seven.take(6), 0, 0, 0, 0, 1), 3)
        assertEquals(19, v2.size - v1.size)
        assertEquals(7, (PacketCodec.decode(v2).packet as Packet.Housekeeping).channels.size)
        val old = PacketCodec.decode(v1).packet as Packet.Housekeeping
        assertEquals(6, old.channels.size); assertEquals(1, old.bootCount)
        assertFailsWith<PacketException> { PacketCodec.decode(v1.copyOf(v1.size - 20).also { it[5] = (it[5] - 20).toByte() }) }
    }

    @Test fun fixturesFile() {
        val f = listOf("../../protocol/fixtures.json", "protocol/fixtures.json").map(::File).firstOrNull { it.exists() }
        if (f == null) { println("fixtures.json absent, skipped"); return }
        val arr = Json.parse(f.readText()) as List<*>
        assertTrue(arr.isNotEmpty())
        var replies = 0
        for (e in arr) {
            val m = e as Map<*, *>
            val name = m["name"] as String
            val bytes = unhex((m["hex"] as String).trim())
            if (name.startsWith("invalid-")) {
                assertFailsWith<PacketException>(name) { PacketCodec.decode(bytes) }
            } else {
                val d = PacketCodec.decode(bytes)
                assertEquals(hex(bytes), hex(PacketCodec.encode(d.packet, d.sequence)), name)
                val say = m["decoded"] as? Map<*, *>
                if (say?.get("kind") == "linkSecurityReply") {
                    val p = d.packet as Packet.SecurityReply; replies++
                    assertEquals(say["pduHex"], hex(p.pdu), name); assertEquals(say["playback"], p.playback, name)
                    assertEquals((say["utcMs"] as Number).toLong(), p.utcMs, name); assertEquals((say["seq"] as Number).toInt(), d.sequence, name)
                }
            }
        }
        assertTrue(replies > 0, "a link security reply")
    }
}
