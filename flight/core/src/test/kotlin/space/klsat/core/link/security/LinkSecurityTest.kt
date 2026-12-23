package space.klsat.core.link.security

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LinkSecurityTest {
    private val store = MemoryStore()
    private val link = LinkSecurity(SCID, store, testKeys)
    private fun send(number: Long, l: LinkSecurity = link) = l.processTc(tcFrame(1, testKey(128), number)).status

    private fun iv(frame: ByteArray): Long = frame.uint(12, 8)

    @Test
    fun acceptsAnAuthenticCommand() {
        val r = link.processTc(tcFrame(1, testKey(128), 1))
        assertEquals(FrameStatus.OK, r.status)
        assertContentEquals(byteArrayOf(1, 2, 3), r.data)
        assertEquals(1, link.association(1)!!.sequence)
        assertEquals(FrameStatus.OK, link.processTc(tcFrame(4, testKey(130), 1, vcid = 1)).status)
    }

    /** Only the VCID of the primary header is authenticated; segment header, SPI, number and data are. */
    @Test
    fun authenticationMask() {
        for (at in listOf(0, 1, 3, 4)) {
            val l = LinkSecurity(SCID, MemoryStore(), testKeys)
            val f = tcFrame(1, testKey(128), 1)
            f[at] = (f[at].toInt() xor 1).toByte()
            assertEquals(FrameStatus.OK, l.processTc(f).status, "octet $at is outside the mask")
        }
        val size = tcFrame(1, testKey(128), 1).size
        for (at in listOf(5, 11, 12, 14, size - 1)) {
            val f = tcFrame(1, testKey(128), 1)
            f[at] = (f[at].toInt() xor 0x40).toByte()
            val status = link.processTc(f).status
            assertTrue(status == FrameStatus.BAD_MAC || (at == 5 && status == FrameStatus.BAD_SPI), "octet $at: $status")
        }
        assertEquals(0, link.association(1)!!.sequence)
    }

    @Test
    fun antiReplayWindow() {
        assertEquals(FrameStatus.BAD_SEQUENCE, send(0))
        assertEquals(FrameStatus.BAD_SEQUENCE, send(1025))
        assertEquals(0, link.association(1)!!.sequence)
        assertEquals(FrameStatus.OK, send(1024))
        assertEquals(FrameStatus.BAD_SEQUENCE, send(1024))
        assertEquals(FrameStatus.BAD_SEQUENCE, send(3))
        assertEquals(FrameStatus.BAD_SEQUENCE, send(2049))
        assertEquals(FrameStatus.OK, send(2048))
    }

    @Test
    fun badSecurityAssociation() {
        fun status(f: ByteArray) = link.processTc(f).status
        assertEquals(FrameStatus.BAD_SPI, status(tcFrame(99, testKey(128), 1)))
        assertEquals(FrameStatus.BAD_SPI, status(tcFrame(11, testKey(128), 1)), "standby SA is not operational")
        assertEquals(FrameStatus.BAD_SPI, status(tcFrame(17, testKey(131), 1)), "downlink SA")
        assertEquals(FrameStatus.BAD_SPI, status(tcFrame(1, testKey(128), 1, vcid = 1)), "other channel")
        assertEquals(FrameStatus.BAD_SPI, status(tcFrame(1, testKey(128), 1, mapId = 1)), "other MAP")
        for (length in 0 until 28) assertTrue(status(tcFrame(1, testKey(128), 1).copyOf(length)) != FrameStatus.OK)
        link.keys.deactivate(128)
        assertEquals(FrameStatus.BAD_SPI, status(tcFrame(1, testKey(128), 1)), "key not active")
    }

    /** 355.1 figure 4-1: 1, 100, alarm, bad SN, bad MAC, bad SA, last SPI, 8 LSBs of the number. */
    @Test
    fun frameSecurityReport() {
        assertEquals("c0000000", link.fsr().toHex())
        send(0x101)
        assertEquals("c0000101", link.fsr().toHex())
        link.processTc(tcFrame(1, testKey(129), 0x102))
        assertEquals("ca000102", link.fsr().toHex())
        send(0x101)
        assertEquals("cc000101", link.fsr().toHex())
        link.processTc(tcFrame(0x1234, testKey(128), 0x1FF))
        assertEquals("c91234ff", link.fsr().toHex())
        send(0x102)
        assertEquals("c8000102", link.fsr().toHex(), "flags clear, alarm stays")
        assertEquals("c8", LinkSecurity(SCID, store, testKeys).fsr().toHex().take(2), "alarm survives a restart")
        link.handle(pdu(0x37))
        assertEquals("c0000102", link.fsr().toHex())
    }

    @Test
    fun protectsTelemetry() {
        val data = ByteArray(1073) { it.toByte() }
        for (vc in 0..2) {
            val spi = 17 + vc
            val header = tmHeader(vc)
            val frame = link.applyTm(header, data)!!
            assertEquals(6 + 14 + data.size + 16, frame.size)
            assertContentEquals(header, frame.copyOf(6))
            assertEquals(spi.toLong(), frame.uint(6, 2))
            assertEquals("000000000000000000000001", frame.copyOfRange(8, 20).toHex())
            // Masked header (VCID only), SPI, IV masked out.
            val aad = byteArrayOf(0, (vc shl 1).toByte(), 0, 0, 0, 0, 0, spi.toByte()) + ByteArray(12)
            val plain = Crypto.gcmOpen(testKey(131 + vc), frame.copyOfRange(8, 20), frame.copyOfRange(20, frame.size), aad)
            assertContentEquals(data, plain)
        }
        assertContentEquals(tmHeader(7) + data, link.applyTm(tmHeader(7), data))
        assertEquals(2, iv(link.applyTm(tmHeader(0), data)!!))
        link.keys.deactivate(131)
        assertNull(link.applyTm(tmHeader(0), data), "nothing leaves in the clear")
        assertNull(link.applyTm(tmHeader(3), data))
    }

    @Test
    fun tcNumbersSurviveARestart() {
        assertEquals(FrameStatus.OK, send(500))
        val after = LinkSecurity(SCID, store, testKeys)
        assertEquals(FrameStatus.BAD_SEQUENCE, send(500, after))
        assertEquals(FrameStatus.OK, send(501, after))
    }

    @Test
    fun noIvRepeatsAcrossRestarts() {
        var l = link
        val seen = mutableSetOf<Long>()
        repeat(4) {
            repeat(3) { assertTrue(seen.add(iv(l.applyTm(tmHeader(0), ByteArray(4))!!))) }
            l = LinkSecurity(SCID, store, testKeys)
        }
        assertEquals(3 * 4097 + 3L, seen.maxOrNull()!!, "each restart resumes past the saved bound")
    }

    @Test
    fun noIvRepeatsHoweverSavesFailAndTheCraftRestarts() {
        for (seed in 1..20) {
            val random = kotlin.random.Random(seed)
            val disk = MemoryStore(); var fails = false
            val flaky = object : space.klsat.core.KeyValueStore {
                override fun getString(key: String) = disk.getString(key)
                override fun putString(key: String, value: String) { if (fails) error("disk") else disk.putString(key, value) }
            }
            fun bound() = Regex("\"iv\":\\{[^}]*?:(\\d+)").find(disk.map["sdls.state"].orEmpty())?.groupValues?.get(1)?.toLong() ?: 0L
            var l = LinkSecurity(SCID, flaky, testKeys)
            val seen = HashSet<Long>(); var highest = 0L
            repeat(300) {
                when (random.nextInt(8)) {
                    0 -> l = LinkSecurity(SCID, flaky, testKeys)
                    1 -> fails = !fails
                    2 -> l.save()
                    3 -> l.canSend(0, random.nextInt(1, 200))
                    else -> repeat(random.nextInt(1, 900)) {
                        l.applyTm(tmHeader(0), ByteArray(1))?.let { f -> assertTrue(seen.add(iv(f)), "seed $seed"); assertTrue(iv(f) <= bound()) }
                    }
                }
                assertTrue(bound() >= highest, "the bound went back"); highest = bound()
            }
            assertTrue(seen.size > 4096)
        }
    }

    @Test
    fun aBoundIsStoredBeforeTheFirstFrameAlsoAfterARestartAndARekey() {
        fun bounds() = Regex("\"iv\":\\{([^}]*)").find(store.map["sdls.state"].orEmpty())?.groupValues?.get(1).orEmpty()
            .split(',').mapNotNull { it.substringAfterLast(':').toLongOrNull() }
        fun frame(l: LinkSecurity): Long { val n = iv(l.applyTm(tmHeader(0), ByteArray(1))!!); assertTrue(bounds().any { it >= n + 2048 }, "$n ${bounds()}"); return n }
        assertEquals(1, frame(link)); assertEquals(2, frame(link))
        val after = LinkSecurity(SCID, store, testKeys)
        assertEquals(4098, frame(after))
        // A new key on the standby SA: its own bound, before its first frame.
        val own = bounds().size
        assertEquals(0, after.handle(otar(134)).size); assertNull(after.lastRefusal)
        for (p in listOf(pdu(0x02, u16(134)), pdu(0x26, u16(27) + u16(134) + bytesOf(500, 12)), pdu(0x2B, u16(27) + bytesOf(channelId(SCID, 0), 4)))) {
            after.handle(p); assertNull(after.lastRefusal)
        }
        assertEquals(501, frame(after)); assertEquals(own + 1, bounds().size)
        assertEquals(501L + 4096 + 1, frame(LinkSecurity(SCID, store, testKeys)))
    }

    @Test
    fun aStoreThatFailsForAWhileStopsNothing() {
        var fails = false; var tries = 0
        val l = LinkSecurity(SCID, object : space.klsat.core.KeyValueStore {
            override fun getString(key: String) = store.getString(key)
            override fun putString(key: String, value: String) { tries++; if (fails) error("disk") else store.putString(key, value) }
        }, testKeys)
        fun frames(n: Int) = (1..n).count { l.applyTm(tmHeader(0), ByteArray(1)) != null }
        assertEquals(1, frames(1)); fails = true
        assertEquals(3000, frames(3000)); assertTrue(tries > 1); fails = false
        assertEquals(3000, frames(3000)); fails = true
        assertTrue(frames(9000) in 2048..4096, "then it stops")
        fails = false; assertEquals(10, frames(10))
    }

    @Test
    fun savesTelemetryCountersRarely() {
        val before = store.writes
        repeat(2049) { link.applyTm(tmHeader(0), ByteArray(1)) }
        assertEquals(1, store.writes - before)
        link.applyTm(tmHeader(0), ByteArray(1))
        assertEquals(2, store.writes - before)
    }

    @Test
    fun resynchronization() {
        send(700)
        link.applyTm(tmHeader(0), ByteArray(1))
        link.keys.deactivate(128)
        fun from(n: Long) = listOf(1, 2, 4).associateWith { n }
        fun file(tm: Int) = KeyFile.parse(
            (131..133).fold(testKeyText()) { t, id -> t.replace(testKey(id).toHex(), testKey(tm + id).toHex()) },
        )
        assertFailsWith<IllegalArgumentException>("TM keys must be new") { link.reset(testKeys, from(5000)) }
        assertFailsWith<IllegalArgumentException> { link.reset(file(10), from(5000) - 4) }
        assertEquals(KeyState.DEACTIVATED, link.keys[128]!!.state, "a refused reset changes nothing")
        link.reset(file(10), mapOf(1 to 5000L, 2 to 1L, 4 to 30L))
        assertEquals(FrameStatus.BAD_SEQUENCE, send(700))
        assertEquals(FrameStatus.BAD_SEQUENCE, send(4999))
        assertEquals(FrameStatus.OK, send(5000))
        assertEquals(mapOf(1 to 5001L, 2 to 1L, 4 to 30L, 11 to 1L, 12 to 1L, 14 to 1L), link.nextTcNumbers())
        link.applyTm(tmHeader(0), ByteArray(1))
        link.reset(file(20), from(10))
        assertEquals(listOf(5001L, 10L, 30L), listOf(1, 2, 4).map { link.nextTcNumbers()[it] }, "never goes back")
        assertFailsWith<IllegalArgumentException>("used before the last reset") { link.reset(file(10), from(10)) }
        assertEquals(1, iv(link.applyTm(tmHeader(0), ByteArray(1))!!), "a new key starts at one")
    }

    @Test
    fun keyFileAndSecrecy() {
        assertTrue(link.trainingKeys)
        assertEquals("Key(id=128, state=active)", link.keys[128].toString())
        val secret = testKey(128).toHex()
        assertFalse("$testKeys ${link.keys.all()} ${link.associations()}".contains(secret))
        val bad = listOf(
            testKeyText().dropLast(3),
            testKeyText(listOf(1, 128)),
            testKeyText().replace(secret, secret.dropLast(2)),
            testKeyText().replace(secret, "zz" + secret.drop(2)),
            testKeyText().replace("\"version\":1", "\"version\":2"),
        )
        for (text in bad) {
            val e = assertFailsWith<IllegalArgumentException> { KeyFile.parse(text) }
            assertNotNull(e.message)
            assertFalse(e.message!!.contains("8080") || e.message!!.contains("8181"), e.message)
            assertNull(e.cause)
        }
        val damaged = MemoryStore().apply { map["sdls.state"] = "{$secret" }
        val e = assertFailsWith<IllegalStateException> { LinkSecurity(SCID, damaged, testKeys) }
        assertFalse(e.message!!.contains(secret))
        assertNull(e.cause)
    }
}
