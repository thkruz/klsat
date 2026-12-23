package space.klsat.core.link.security

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ProceduresTest {
    private val store = MemoryStore()
    private val link = LinkSecurity(SCID, store, testKeys) { n -> ByteArray(n) { 5 } }

    private fun done(pdu: ByteArray): List<ByteArray> =
        link.handle(pdu).also { assertNull(link.lastRefusal) }

    private fun refused(pdu: ByteArray) {
        val before = snapshot()
        assertEquals(0, link.handle(pdu).size)
        assertNotNull(link.lastRefusal, pdu.toHex())
        assertEquals(before, snapshot(), pdu.toHex())
    }

    private fun reply(pdu: ByteArray): String = done(pdu).single().toHex()

    private fun snapshot(): String {
        link.save()
        return store.map.getValue("sdls.state")
    }

    private val gvc = bytesOf(channelId(SCID, 1, 0), 4)
    private fun rekey(tag: Int, spi: Int, key: Int, number: Long = 0) = pdu(tag, u16(spi) + u16(key) + bytesOf(number, 12))

    @Test
    fun changesAKeyWithoutAGap() {
        done(otar(134, 135))
        assertEquals(KeyState.PRE_ACTIVE, link.keys[134]!!.state)
        done(pdu(0x02, u16(134) + u16(135)))
        assertEquals(KeyState.ACTIVE, link.keys[134]!!.state)

        val challenge = ByteArray(16) { 9 }
        val answer = done(pdu(0x04, u16(134) + challenge)).single()
        assertEquals("840170" + "0086" + "85" + "05".repeat(11), answer.toHex().take(3 * 2 + 4 + 24))
        assertEquals(3 + 46, answer.size)
        val opened = Crypto.gcmOpen(testKey(40), answer.copyOfRange(5, 17), answer.copyOfRange(17, 49))
        assertContentEquals(challenge, opened)

        done(rekey(0x16, 14, 134, 50))
        assertEquals(SaState.KEYED, link.association(14)!!.state)
        done(pdu(0x1B, u16(14) + gvc))
        assertEquals(SaState.OPERATIONAL, link.association(14)!!.state)
        assertEquals(FrameStatus.BAD_SEQUENCE, link.processTc(tcFrame(14, testKey(40), 50, vcid = 1)).status)
        assertEquals(FrameStatus.OK, link.processTc(tcFrame(14, testKey(40), 51, vcid = 1)).status)
        done(pdu(0x1E, u16(4)))
        done(pdu(0x19, u16(4)))
        done(pdu(0x03, u16(130)))
        assertEquals(KeyState.DEACTIVATED, link.keys[130]!!.state)
        assertNull(link.association(4)!!.keyId)

        val after = LinkSecurity(SCID, store, testKeys)
        assertEquals(SaState.UNKEYED, after.association(4)!!.state)
        assertEquals(KeyState.DEACTIVATED, after.keys[130]!!.state)
        assertEquals(FrameStatus.OK, after.processTc(tcFrame(14, testKey(40), 52, vcid = 1)).status)
    }

    @Test
    fun keepsSafeReachable() {
        for (p in listOf(pdu(0x1E, u16(4)), pdu(0x03, u16(130)), pdu(0x03, u16(128) + u16(130)))) {
            refused(p)
            assertEquals("would leave uplink VC 1 without a working SA", link.lastRefusal)
        }
        assertEquals(KeyState.ACTIVE, link.keys[128]!!.state)
        assertEquals(FrameStatus.OK, link.processTc(tcFrame(4, testKey(130), 1, vcid = 1)).status)
    }

    @Test
    fun numbersAndWindowsOfTheSafeChannelStay() {
        for (spi in listOf(4, 14)) {
            refused(pdu(0x1A, u16(spi) + bytesOf(0xFFFF_FFFFL, 12)))
            refused(pdu(0x15, u16(spi) + bytesOf(1, 4)))
        }
        // A standby that is out of numbers takes over, but not alone.
        done(otar(134))
        done(pdu(0x02, u16(134)))
        done(rekey(0x16, 14, 134))
        link.association(14)!!.sequence = MAX_TC_NUMBER
        done(pdu(0x1B, u16(14) + gvc))
        refused(pdu(0x1E, u16(4)))
        refused(pdu(0x03, u16(130)))
        // Nor one of another SPI with a window of one.
        done(pdu(0x15, u16(11) + bytesOf(1, 4)))
        done(otar(135))
        done(pdu(0x02, u16(135)))
        done(rekey(0x16, 11, 135))
        done(pdu(0x1B, u16(11) + gvc))
        refused(pdu(0x1E, u16(4)))
        refused(pdu(0x15, u16(11) + bytesOf(1, 4)))
    }

    @Test
    fun noNumberInTheUpperHalf() {
        done(otar(134, 135)); done(pdu(0x02, u16(134) + u16(135)))
        for (spi in listOf(1, 2, 11, 12)) refused(pdu(0x1A, u16(spi) + bytesOf(1L shl 31, 12)))
        for (spi in listOf(17, 18, 19, 27, 28, 29)) refused(pdu(0x2A, u16(spi) + bytesOf(1L shl 61, 12)))
        for (spi in listOf(11, 12, 14)) refused(rekey(0x16, spi, 134, 1L shl 31))
        refused(rekey(0x26, 27, 135, 1L shl 61))
        done(pdu(0x1A, u16(1) + bytesOf((1L shl 31) - 1, 12)))
        done(rekey(0x16, 14, 134, (1L shl 31) - 1)); done(rekey(0x26, 27, 135, (1L shl 61) - 1))
        assertEquals(FrameStatus.OK, link.processTc(tcFrame(1, testKey(128), 1L shl 31)).status, "counting goes on")
    }

    /** A craft that stops right after a procedure has done it. */
    @Test
    fun everyProcedureIsStoredAtOnce() {
        val tc = hexOrNull("40101000000102" + "0c0000fc0000ffffffffffffff" + "0400000014" + "0400000040")!!
        link.processTc(tcFrame(99, testKey(128), 7)) // an alarm to reset
        for (p in listOf(
            otar(134, 135), pdu(0x02, u16(134)), pdu(0x02, u16(135)), rekey(0x16, 11, 134, 5), pdu(0x1B, u16(11) + bytesOf(channelId(SCID, 0, 0), 4)),
            pdu(0x1E, u16(1)), pdu(0x19, u16(1)), pdu(0x03, u16(128)), pdu(0x14, u16(1)), pdu(0x11, u16(30) + tc),
            pdu(0x1A, u16(2) + bytesOf(77, 12)), pdu(0x15, u16(2) + bytesOf(10, 4)), pdu(0x2A, u16(18) + bytesOf(9, 12)), pdu(0x37),
        )) {
            val before = store.map.getValue("sdls.state"); done(p); val after = store.map.getValue("sdls.state")
            assertTrue(before != after, "${p.toHex()} is not stored"); assertEquals(after, snapshot(), p.toHex())
        }
        val restarted = LinkSecurity(SCID, store, testKeys)
        assertTrue(restarted.keys.isActive(135)); assertEquals(FrameStatus.OK, restarted.processTc(tcFrame(11, testKey(40), 6)).status)
    }

    @Test
    fun keyRules() {
        refused(otar(134, master = 2))
        refused(otar(128))
        refused(otar(5))
        refused(otar(134, 134))
        refused(otar(*IntArray(29) { 134 + it }))
        refused(otar(134).also { it[it.size - 1] = (it.last() + 1).toByte() })
        refused(pdu(0x02, u16(128)))
        refused(pdu(0x03, u16(200)))
        refused(pdu(0x04, u16(1) + ByteArray(16)))
        done(otar(134))
        refused(pdu(0x03, u16(134)))
        refused(pdu(0x04, u16(134) + ByteArray(16))) // still pre-active
        refused(pdu(0x04, u16(128) + ByteArray(16) + u16(128) + ByteArray(16)))
        refused(otar(135, material = 39)) // the bytes of key 134
        refused(otar(135, material = 127)) // the bytes of key 128
        done(otar(134, material = 70))
        refused(otar(136, material = 38)) // the bytes that key 134 had before
        assertTrue(link.keys.deactivate(128) && link.keys.destroy(128))
        link.save()
        val after = LinkSecurity(SCID, store, testKeys)
        assertEquals(0, after.handle(otar(136, material = 126)).size)
        assertEquals("key 136 repeats a key", after.lastRefusal) // destroyed, and the craft restarted
        refused(pdu(0x02, u16(134) + u16(200)))
        assertEquals(KeyState.PRE_ACTIVE, link.keys[134]!!.state)
    }

    @Test
    fun aKeyHeldByAnSaIsNotReplaced() {
        done(otar(134))
        done(pdu(0x02, u16(134)))
        done(rekey(0x16, 11, 134))
        done(pdu(0x03, u16(134)))
        refused(otar(134, material = 60))
        done(pdu(0x19, u16(11)))
        done(otar(134, material = 60))
    }

    @Test
    fun aTmKeyNeverStartsAgainLower() {
        repeat(3) { link.applyTm(tmHeader(0), ByteArray(1)) }
        done(pdu(0x2E, u16(17)))
        done(pdu(0x29, u16(17)))
        refused(rekey(0x26, 17, 131, 2))
        done(rekey(0x26, 17, 131, 3))
    }

    @Test
    fun aDownlinkKeyChangesWithoutAGap() {
        assertEquals("af0018" + "001b01", reply(pdu(0x2F, u16(27))))
        done(otar(134))
        done(pdu(0x02, u16(134)))
        done(rekey(0x26, 27, 134))
        assertEquals(17, link.applyTm(tmHeader(0), ByteArray(1))!!.uint(6, 2))
        done(pdu(0x2B, u16(27) + bytesOf(channelId(SCID, 0), 4)))
        assertEquals(27, link.applyTm(tmHeader(0), ByteArray(1))!!.uint(6, 2))
        done(pdu(0x2E, u16(17)))
        done(pdu(0x29, u16(17)))
        done(pdu(0x03, u16(131)))
        assertEquals(27, link.applyTm(tmHeader(0), ByteArray(1))!!.uint(6, 2))
    }

    @Test
    fun saStateMachine() {
        refused(rekey(0x16, 1, 134))
        done(otar(134))
        refused(rekey(0x16, 1, 134))
        refused(rekey(0x16, 11, 128))
        refused(pdu(0x1B, u16(11) + gvc))
        refused(pdu(0x1E, u16(11)))
        refused(pdu(0x19, u16(1)))
        refused(pdu(0x14, u16(1)))
        refused(rekey(0x26, 11, 134))
        refused(rekey(0x16, 11, 134)) // still pre-active
        done(pdu(0x02, u16(134)))
        done(rekey(0x16, 11, 134))
        refused(pdu(0x1B, u16(11) + gvc + gvc))
        refused(pdu(0x1B, u16(11) + gvc + bytesOf(channelId(SCID, 1, 0), 4))) // two virtual channels
        refused(pdu(0x1B, u16(11) + bytesOf(channelId(SCID + 1, 0, 0), 4)))
        refused(pdu(0x1B, u16(11) + bytesOf(channelId(SCID, 2, 0), 4)))
    }

    @Test
    fun statusAndNumbers() {
        assertEquals("9f0018" + "000103", reply(pdu(0x1F, u16(1))))
        assertEquals("9f0018" + "000b01", reply(pdu(0x1F, u16(11))))
        assertEquals("af0018" + "006300", reply(pdu(0x2F, u16(99))))
        done(pdu(0x1E, u16(1)))
        assertEquals("9f0018" + "00010e", reply(pdu(0x1F, u16(1))))

        done(pdu(0x1A, u16(2) + bytesOf(77, 12)))
        assertEquals("900030" + "0002" + "0000004d", reply(pdu(0x10, u16(2))))
        done(pdu(0x15, u16(2) + bytesOf(10, 4)))
        assertEquals(FrameStatus.BAD_SEQUENCE, link.processTc(tcFrame(2, testKey(129), 88, mapId = 1)).status)
        assertEquals(FrameStatus.OK, link.processTc(tcFrame(2, testKey(129), 87, mapId = 1)).status)
        refused(pdu(0x1A, u16(2) + bytesOf(1L shl 32, 12)))
        refused(pdu(0x15, u16(2) + bytesOf(0, 4)))

        done(pdu(0x2A, u16(17) + bytesOf(100, 12)))
        assertEquals("a00070" + "0011" + "000000000000000000000064", reply(pdu(0x20, u16(17))))
        assertEquals(101, link.applyTm(tmHeader(0), ByteArray(1))!!.uint(12, 8))
        refused(pdu(0x2A, u16(17) + bytesOf(5, 12)))
        refused(pdu(0x2A, u16(17) + bytesOf(100, 12)))
        done(pdu(0x2A, u16(17) + bytesOf(101, 12)))
        assertEquals(102, link.applyTm(tmHeader(0), ByteArray(1))!!.uint(12, 8))
    }

    @Test
    fun createsAndDeletes() {
        val tc = hexOrNull("40101000000102" + "0c0000fc0000ffffffffffffff" + "0400000014" + "0400000040")!!
        done(pdu(0x11, u16(30) + tc))
        assertEquals("9f0018" + "001e01", reply(pdu(0x1F, u16(30))))
        assertEquals(20, link.association(30)!!.sequence)
        assertEquals(64, link.association(30)!!.window)
        refused(pdu(0x11, u16(30) + tc))
        refused(pdu(0x21, u16(31) + tc))
        refused(pdu(0x11, u16(0) + tc))
        for (n in 0 until tc.size) refused(pdu(0x11, u16(31) + tc.copyOf(n)))
        val short = u16(0x4010) + byteArrayOf(16, 0, 0, 0, 0, 4, 0, 0, 0, 20, 2, 0, 64)
        refused(pdu(0x11, u16(31) + short)) // no suite and no mask
        for (i in tc.indices) if (i !in 21..24 && i !in 26..29) {
            refused(pdu(0x11, u16(31) + tc.copyOf().also { it[i] = (it[i] + 1).toByte() }))
        }
        val tm = hexOrNull(
            "cc0010" + "0101" + "0c000000000000000000000005" + "0101" + "14000e00000000ffff000000000000000000000000" + "00" + "0400100000",
        )!!
        done(pdu(0x21, u16(31) + tm))
        assertEquals(false, link.association(31)!!.uplink)
        assertEquals(5, link.association(31)!!.sequence)
        done(pdu(0x14, u16(30)))
        assertNull(link.association(30))
        assertEquals("9f0018" + "001e04", reply(pdu(0x1F, u16(30))))
    }

    @Test
    fun monitoring() {
        assertEquals("b10000", reply(pdu(0x31)))
        assertEquals("b20020" + "00000040", reply(pdu(0x32)))
        link.processTc(tcFrame(99, testKey(128), 7))
        refused(pdu(0x3F))
        assertEquals("b30090" + "0100300063" + "00000007" + "04003000000000003f", reply(pdu(0x33)))
        assertEquals("b40020" + "00000040", reply(pdu(0x34)))
        assertEquals("b50008" + "00", reply(pdu(0x35)))
        assertEquals(0, done(pdu(0x37)).size)
    }

    @Test
    fun malformedPdusChangeNothing() {
        val good = listOf(
            otar(134), pdu(0x02, u16(134)), pdu(0x03, u16(128)), rekey(0x16, 11, 134), pdu(0x1B, u16(11) + gvc),
            pdu(0x1E, u16(1)), pdu(0x19, u16(1)), pdu(0x14, u16(11)), pdu(0x1A, u16(1) + bytesOf(9, 12)),
            pdu(0x15, u16(1) + bytesOf(9, 4)), pdu(0x31), pdu(0x37),
        )
        for (p in good) {
            for (n in 0 until p.size) refused(p.copyOf(n))
            refused(p + byteArrayOf(0))
            refused(p.clone().also { it[2] = (it[2] + 1).toByte() })
            refused(p.clone().also { it[0] = (it[0].toInt() or 0x80).toByte() })
            refused(p.clone().also { it[0] = (it[0].toInt() or 0x40).toByte() })
        }
        assertTrue(link.events().isNotEmpty())
    }
}
