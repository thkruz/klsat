package space.klsat.core.link

import space.klsat.core.*
import space.klsat.core.link.security.Crypto
import space.klsat.core.link.security.KeyFile
import space.klsat.core.link.security.bytesOf
import space.klsat.core.link.security.testKey
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Encoding of a CLTU, which only the ground needs (231.0 sections 3, 5 and 6). */
object CltuEncoder {
    /** Long division of the information bits, shifted by 7, by x^7+x^6+x^2+1. */
    fun codeword(info: ByteArray): ByteArray {
        var r = java.math.BigInteger(1, info).shiftLeft(7)
        val g = java.math.BigInteger.valueOf(0b11000101)
        while (r.bitLength() > 7) r = r.xor(g.shiftLeft(r.bitLength() - 8))
        return info + (((r.toInt() xor 0x7F) shl 1).toByte())
    }

    /** x^8+x^6+x^4+x^3+x^2+x+1 as a recurrence on the output bits, from eight ones. */
    fun randomize(data: ByteArray): ByteArray {
        val bits = IntArray(data.size * 8 + 8) { 1 }
        for (n in 8 until bits.size) bits[n] = intArrayOf(0, 1, 2, 3, 4, 6).fold(0) { v, k -> v xor bits[n - 8 + k] }
        return ByteArray(data.size) { i -> (0 until 8).fold(0) { v, b -> (v shl 1) or bits[i * 8 + b] }.xor(data[i].toInt()).toByte() }
    }

    fun encode(data: ByteArray, randomize: Boolean = true): ByteArray {
        val filled = (if (randomize) randomize(data) else data) + ByteArray((7 - data.size % 7) % 7) { 0x55 }
        return filled.asList().chunked(7).fold(hex("EB90")) { a, w -> a + codeword(w.toByteArray()) } + hex("C5C5C5C5C5C5C579")
    }
}

internal fun flip(b: ByteArray, vararg bits: Int) =
    b.copyOf().also { for (bit in bits) it[bit / 8] = (it[bit / 8].toInt() xor (0x80 ushr (bit % 8))).toByte() }

/** One received transfer frame. */
class Received(val vc: Int, val mc: Int, val vcCount: Int, val ocf: ByteArray, val iv: Long?, val data: ByteArray) {
    val isFsr get() = ocf[0].toInt() and 0x80 != 0
}

/** The ground's end of the link, written for the tests from the books and the design. */
class TestGround(val scid: Int = SpaceLinkConfig.KLSAT_1, key: (Int) -> ByteArray) {
    val keys = HashMap<Int, ByteArray>().also { m -> (listOf(1) + (128..133)).forEach { m[it] = key(it) } }
    /** Key of each SPI. */
    val sas = hashMapOf(1 to 128, 2 to 129, 4 to 130, 17 to 131, 18 to 132, 19 to 133)
    val lastTc = HashMap<Int, Long>()
    var vs = 0
    /** Frames may get lost. Otherwise a jump in a frame count is an error. */
    var gaps = false
    /** For command numbers. */
    var nextId = 100L
    private var bd = 0

    val frames = ArrayList<Received>()
    val packets = ArrayList<Decoded>()
    /** Virtual channel of each entry of [packets]. */
    val channels = ArrayList<Int>()
    private val partial = HashMap<Int, ByteArray>()

    val clcw get() = frames.last { !it.isFsr }.ocf
    val lockout get() = clcw[2].toInt() and 0x20 != 0
    val retransmit get() = clcw[2].toInt() and 0x08 != 0
    val reportValue get() = clcw[3].toInt() and 0xFF
    val farmB get() = (clcw[2].toInt() ushr 1) and 3
    val fsr get() = frames.last { it.isFsr }.ocf
    /** Alarm, bad sequence number, bad MAC, bad SA. */
    val fsrFlags get() = (3 downTo 0).map { fsr[0].toInt() ushr it and 1 }.joinToString("")
    val fsrSpi get() = ((fsr[1].toInt() and 0xFF) shl 8) or (fsr[2].toInt() and 0xFF)

    // ---------------- uplink ----------------

    fun frame(
        data: ByteArray, spi: Int, vc: Int = 0, map: Int = 0, bypass: Boolean = false, flags: Int = 3,
        ns: Int = if (bypass) bd++ and 0xFF else vs.also { vs = (vs + 1) and 0xFF }, number: Long? = null,
        key: ByteArray = keys.getValue(sas[spi] ?: 128),
    ): ByteArray {
        val n = number ?: ((lastTc[spi] ?: 0L) + 1).also { lastTc[spi] = it }
        val length = 5 + 1 + 6 + data.size + 16 + 2 - 1
        val header = byteArrayOf(((if (bypass) 0x20 else 0) or (scid ushr 8)).toByte(), scid.toByte(), ((vc shl 2) or (length ushr 8)).toByte(), length.toByte(), ns.toByte())
        val rest = byteArrayOf(((flags shl 6) or map).toByte()) + bytesOf(spi.toLong(), 2) + bytesOf(n, 4) + data
        return closed(header + rest + Crypto.cmac(key, byteArrayOf(0, 0, (vc shl 2).toByte(), 0, 0) + rest))
    }

    private fun closed(octets: ByteArray) = octets + bytesOf(Crc16.compute(octets).toLong(), 2)

    fun control(data: ByteArray): ByteArray =
        CltuEncoder.encode(closed(byteArrayOf((0x30 or (scid ushr 8)).toByte(), scid.toByte(), 0, (5 + data.size + 2 - 1).toByte(), 0) + data))
    fun unlock() = control(byteArrayOf(0))
    fun setVr(v: Int) = control(byteArrayOf(0x82.toByte(), 0, v.toByte())).also { vs = v }

    fun ad(packet: ByteArray) = CltuEncoder.encode(frame(packet, 1))
    fun expedited(packet: ByteArray) = CltuEncoder.encode(frame(packet, 4, vc = 1, bypass = true))
    fun security(pdu: ByteArray, spi: Int = 2) = CltuEncoder.encode(frame(securityPacket(pdu), spi, map = 1))
    /** A command packet with APID 12 and no secondary header. */
    fun securityPacket(pdu: ByteArray) = bytesOf(0x100C, 2) + bytesOf(0xC000, 2) + bytesOf(pdu.size - 1L, 2) + pdu

    // ---------------- downlink ----------------

    fun receive(cadu: ByteArray): Received {
        assertEquals(1279, cadu.size); assertContentEquals(hex("1ACFFC1D"), cadu.copyOf(4))
        val block = TmRandomizer.apply(cadu.copyOfRange(4, cadu.size)); val f = block.copyOf(1115)
        assertContentEquals(ReedSolomon.encode(f), block)
        fun u8(i: Int) = f[i].toInt() and 0xFF
        assertEquals(0, Crc16.compute(f)); assertEquals(scid, (u8(0) shl 4) or (u8(1) ushr 4))
        val vc = (u8(1) ushr 1) and 7; val fhp = ((u8(4) and 7) shl 8) or u8(5)
        // Frames were lost on the way, so an open packet cannot be completed.
        if (gaps) { if (frames.lastOrNull { it.vc == vc }?.let { (it.vcCount + 1) and 0xFF != u8(3) } == true) partial.remove(vc) }
        else frames.lastOrNull()?.let { assertEquals((it.mc + 1) and 0xFF, u8(2), "master channel count") }
        if (!gaps) frames.lastOrNull { it.vc == vc }?.let { assertEquals((it.vcCount + 1) and 0xFF, u8(3), "count of VC $vc") }
        val ocf = f.copyOfRange(1109, 1113)
        val r = if (vc == 7) { assertEquals(0x7FE, fhp); Received(vc, u8(2), u8(3), ocf, null, f.copyOfRange(6, 1109)) } else {
            val spi = (u8(6) shl 8) or u8(7); val iv = f.copyOfRange(8, 20)
            val aad = byteArrayOf(0, (u8(1) and 0x0E).toByte(), 0, 0, 0, 0) + bytesOf(spi.toLong(), 2) + ByteArray(12)
            val data = assertNotNull(Crypto.gcmOpen(keys.getValue(sas.getValue(spi)), iv, f.copyOfRange(20, 1109), aad), "MAC of VC $vc")
            Received(vc, u8(2), u8(3), ocf, java.math.BigInteger(1, iv).toLong(), data).also { unpack(vc, fhp, data) }
        }
        return r.also { frames.add(it) }
    }

    private fun unpack(vc: Int, fhp: Int, data: ByteArray) {
        val before = partial.remove(vc)
        if (before == null && fhp == 0x7FF) return
        var buffer = if (before != null) before + data else data.copyOfRange(fhp, data.size)
        if (before != null && fhp != 0x7FF) assertTrue(fhp <= data.size)
        while (buffer.size >= 6) {
            val length = 7 + (((buffer[4].toInt() and 0xFF) shl 8) or (buffer[5].toInt() and 0xFF))
            if (buffer.size < length) break
            val idle = buffer[0].toInt() and 7 == 7 && buffer[1] == 0xFF.toByte()
            if (!idle) { packets.add(PacketCodec.decode(buffer.copyOf(length))); channels.add(vc) }
            buffer = buffer.copyOfRange(length, buffer.size)
        }
        if (buffer.isNotEmpty()) partial[vc] = buffer
    }

    /** The craft dropped its open packets, or the connection is new. */
    fun forgetParts() = partial.clear()
}

/** Key files for these tests: every octet of a key is its ID, or [offset] more. */
fun linkTestKeys(offset: Int = 0) = """{"format":"klgs-link-keys","version":1,"publicTraining":true,"keys":[${
    (listOf(1) + (128..133)).joinToString(",") { id ->
        """{"id":$id,"kind":"${if (id < 128) "master" else "session"}","state":"active","hex":"${"%02x".format(id + offset).repeat(32)}"}"""
    }}]}"""

/** A core with the link, its sink and a ground. */
class LinkRig(
    val kv: KeyValueStore = MemoryKeyValueStore(), link: SpaceLinkConfig? = SpaceLinkConfig(SpaceLinkConfig.KLSAT_1, KeyFile.parse(linkTestKeys()), allowReset = true),
    val camera: FakeCamera = FakeCamera(), config: FlightConfig = FlightConfig(), val store: ImageStore = MemoryImageStore(), var ground: TestGround = TestGround(key = ::testKey),
    vehicle: VehicleModel? = null, environment: EnvironmentProvider? = null, sensors: SensorsProvider? = null, attitude: AttitudeProvider? = null,
) {
    val clock = FakeClock()
    val texts = ArrayList<String>()
    /** Every binary message, and those that are no CADU. */
    val raw = ArrayList<ByteArray>()
    val plain = ArrayList<Decoded>()
    val log = ArrayList<String>()
    /** Binary messages that do not arrive. */
    var lost: (ByteArray) -> Boolean = { false }
    private val sink = object : FlightSink {
        // Parts of packets are gone when the transmitter stops.
        override fun sendText(json: String) { texts.add(json); if ("\"transmitting\":false" in json) ground.forgetParts() }
        override fun sendBinary(packet: ByteArray) {
            if (lost(packet)) return
            raw.add(packet)
            if (packet.size == 1279 && packet[0] == 0x1A.toByte()) ground.receive(packet) else plain.add(PacketCodec.decode(packet))
        }
    }
    val core = FlightCore(config.copy(link = link), clock, sink, kv, store, camera, null, attitude, { log.add(it) }, sensors, environment = environment, vehicle = vehicle)
    private var token = Any()

    fun connect(link: String? = "1") {
        token = Any(); core.linkOpened(token); ground.forgetParts(); core.sendHello()
        core.onText("""{"type":"paired","missionId":"m-1"${link?.let { ",\"link\":$it" } ?: ""}}""")
    }
    fun disconnect() = core.linkClosed(token)
    fun step(ms: Long, stepMs: Long = 50) { var done = 0L; while (done < ms) { clock.mono += stepMs; done += stepMs; core.tick(clock.mono) } }

    fun packet(op: Int, vararg args: Byte, id: Long = ground.nextId++) = PacketCodec.encode(Packet.Command(clock.utcMs(), id, op, args), 0).also { lastId = id }
    var lastId = 0L
    fun send(cltu: ByteArray) = core.onBinary(cltu)
    /** Sends on the sequence controlled channel and returns the stages of the answer in frames. */
    fun command(op: Int, vararg args: Byte): List<Int> { send(ground.ad(packet(op, *args))); step(50); return stages() }
    fun stages(id: Long = lastId) = answers(ground.packets, id).map { it.stage }
    fun answers(from: List<Decoded>, id: Long = lastId) = from.map { it.packet }.filterIsInstance<Packet.Verification>().filter { it.commandId == id }
    fun securityReplies() = ground.packets.map { it.packet }.filterIsInstance<Packet.SecurityReply>().map { it.pdu }
}
