package space.klsat.core.link

import space.klsat.core.Json
import space.klsat.core.link.security.*
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The shared vectors of protocol/vectors, made by the ground's code, against the craft's. Every case is either checked or
 * named in the list of those that the craft has no code for, so that a new case cannot pass unseen.
 */
class VectorsTest {
    private class Case(val m: Map<*, *>) {
        val name get() = text("name")
        fun text(k: String) = m[k] as String
        fun oct(k: String) = hex(text(k))
        fun int(k: String) = (m[k] as Number).toInt()
        fun flag(k: String) = m[k] == true
        fun sub(k: String) = Case(m[k] as Map<*, *>)
        fun has(k: String) = m[k] != null
        fun list(k: String) = (m[k] as List<*>).map { Case(it as Map<*, *>) }
    }

    private fun file(name: String): Any? {
        var dir: File? = File("").absoluteFile
        while (dir != null && !File(dir, "protocol/vectors").isDirectory) dir = dir.parentFile
        return Json.parse(File(assertNotNull(dir, "protocol/vectors"), "protocol/vectors/$name").readText())
    }

    private fun cases(file: Any?) = (file as List<*>).map { Case(it as Map<*, *>) }

    @Test
    fun coding() {
        val skipped = ArrayList<String>()
        for (c in cases(file("coding.json"))) {
            val input = c.oct("in"); val out = c.oct("out"); val options = c.sub("options")
            when (c.text("op")) {
                "tmRandomize" -> if (options.text("kind") == "long") assertContentEquals(out, TmRandomizer.apply(input), c.name) else skipped.add(c.name)
                "rsEncode" -> if (options.int("interleave") == ReedSolomon.DEPTH) assertContentEquals(out, ReedSolomon.encode(input), c.name) else skipped.add(c.name)
                "encodeCadu" -> assertContentEquals(out, Cadu.encode(input), c.name)
                // The craft only decodes these; the test's own encoder stands for the ground elsewhere, so it is checked too.
                "bchEncode" -> assertContentEquals(out, CltuEncoder.codeword(input), c.name)
                "tcRandomize" -> assertContentEquals(out, CltuEncoder.randomize(input), c.name)
                "encodeCltu" -> {
                    assertContentEquals(out, CltuEncoder.encode(input, options.flag("randomize")), c.name)
                    // The craft's decoder always derandomizes.
                    if (!options.flag("randomize")) continue
                    val decoded = assertNotNull(Cltu.decode(out), c.name)
                    assertContentEquals(input, decoded.data.copyOf(input.size), c.name)
                    assertEquals(0, decoded.correctedBits)
                    val repaired = assertNotNull(Cltu.decode(flip(out, 16 + 5)), c.name)
                    assertContentEquals(input, repaired.data.copyOf(input.size), c.name)
                    assertEquals(1, repaired.correctedBits)
                }
                else -> skipped.add(c.name)
            }
        }
        assertEquals(listOf("tm-randomizer-legacy", "rs-e16-i1", "rs-e16-i1-shortened"), skipped, "cases the craft has no code for")
    }

    @Test
    fun frames() {
        val skipped = ArrayList<String>()
        val segments = TcReassembler()
        for (c in cases(file("frames.json"))) {
            val f = c.sub("fields"); val bytes = c.oct("bytes")
            when (c.text("op")) {
                "appendCrc16" -> assertEquals(bytes.uint(bytes.size - 2, 2).toInt(), Crc16.compute(f.oct("data")), c.name)
                "encodeTmFrame" -> {
                    val secured = f.has("securityHeader")
                    val fixed = object : TmSecurity {
                        override fun headerLength(vc: Int) = f.oct("securityHeader").size
                        override fun trailerLength(vc: Int) = f.oct("securityTrailer").size
                        override fun protect(vc: Int, primaryHeader: ByteArray, data: ByteArray) = Protected(f.oct("securityHeader"), data, f.oct("securityTrailer"))
                    }
                    val channel = TmChannel(f.int("scid"), { f.oct("ocf") }, if (secured) fixed else null)
                    channel.restore(TmCounts(f.int("mcCount"), mapOf(f.int("vcid") to f.int("vcCount")), 0))
                    assertContentEquals(bytes, channel.send(f.int("vcid"), f.oct("data")).single(), c.name)
                }
                "TmSender.idleFrame" -> assertContentEquals(bytes, TmChannel(f.int("scid"), { f.oct("ocf") }).idle(), c.name)
                "encodeTcFrame" -> {
                    val secured = f.has("securityHeader")
                    val lengths = if (secured) SecurityLengths(f.oct("securityHeader").size, f.oct("securityTrailer").size) else SecurityLengths()
                    val frame = TcFrame.decode(bytes, f.int("scid")) { lengths }
                    assertEquals(listOf(f.flag("bypass"), false, f.int("vcid"), f.int("sequenceNumber")), listOf(frame.bypass, frame.control, frame.vcid, frame.sequence), c.name)
                    val segment = f.sub("segmentHeader")
                    assertEquals(listOf(segment.int("sequenceFlags"), segment.int("mapId")), listOf(frame.segmentFlags, frame.mapId), c.name)
                    assertContentEquals(f.oct("data"), frame.data, c.name)
                    if (secured) {
                        assertContentEquals(f.oct("securityHeader"), frame.securityHeader)
                        assertContentEquals(f.oct("securityTrailer"), frame.securityTrailer)
                    }
                    if (f.has("unit")) {
                        val unit = segments.accept(frame.vcid, frame.mapId!!, frame.segmentFlags!!, frame.data)
                        if (frame.segmentFlags == Segment.LAST) assertContentEquals(f.oct("unit"), unit, c.name) else assertNull(unit, c.name)
                    }
                }
                "encodeControlFrame" -> {
                    val frame = TcFrame.decode(bytes, f.int("scid")); val command = f.sub("command")
                    assertTrue(frame.control && frame.bypass, c.name)
                    val expected = if (command.text("type") == "unlock") ControlCommand.Unlock else ControlCommand.SetVr(command.int("vr"))
                    assertEquals(expected, ControlCommand.decode(frame.data), c.name)
                }
                "encodeClcw" -> if (f.int("statusField") == 0) assertContentEquals(
                    bytes,
                    Clcw(f.int("vcid"), f.flag("noRf"), f.flag("noBitLock"), f.flag("lockout"), f.flag("wait"), f.flag("retransmit"), f.int("farmB"), f.int("reportValue")).encode(),
                    c.name,
                ) else skipped.add(c.name)
                else -> skipped.add(c.name)
            }
        }
        assertEquals(
            // Space packets have their own fixtures (codec-fixtures.json), other time codes are not in use, and the craft's status field is 0.
            listOf("packet-tm", "packet-tc", "packet-idle-7", "packet-idle-64", "cuc-4-3", "cuc-extended", "cds-16-ms", "cds-24-ps", "ascii-a", "clcw-all-set"),
            skipped,
        )
    }

    @Test
    fun farm1() {
        val all = Case(file("farm1.json") as Map<*, *>).list("cases")
        assertTrue(all.isNotEmpty())
        val skipped = ArrayList<String>()
        for (c in all) {
            // The craft's window has two equal halves.
            if (c.int("pw") != c.int("nw")) { skipped.add(c.name); continue }
            val farm = Farm1(window = c.int("pw") * 2)
            c.list("steps").forEachIndexed { i, step ->
                val e = step.sub("in"); val where = "${c.name}, step $i, ${step.text("cell")}"
                val action = when (val op = e.text("op")) {
                    "frame" -> when (e.text("type")) {
                        "AD" -> if (farm.typeAd(e.int("ns"), e.flag("bufferFree"))) "accept" else "discard"
                        "BD" -> if (farm.typeBd()) "accept" else "discard"
                        else -> if (!e.has("control")) "discard" else {
                            val control = e.sub("control")
                            val ignored = control.text("type") != "unlock" && farm.lockout
                            farm.control(if (control.text("type") == "unlock") ControlCommand.Unlock else ControlCommand.SetVr(control.int("vr")))
                            if (ignored) "discard" else "execute"
                        }
                    }
                    "buffer-released" -> { farm.bufferRelease(); null }
                    "invalid-frame" -> "discard" // TcFrame.decode throws, and FARM-1 does not hear of it
                    else -> { assertEquals("report", op); null }
                }
                assertEquals(step.m["action"], action, where)
                val after = step.sub("after")
                assertEquals(
                    listOf<Any>(after.int("state") - 1, after.int("vr"), after.flag("lockout"), after.flag("wait"), after.flag("retransmit"), after.int("farmB") and 3),
                    listOf<Any>(farm.state.ordinal, farm.vr, farm.lockout, farm.wait, farm.retransmit, farm.farmB and 3), where,
                )
            }
        }
        assertEquals(listOf("No repeats allowed: PW = W = 256, NW = 0, so lockout is impossible"), skipped)
    }

    // ---------------- link security ----------------

    private val security by lazy { Case(file("security.json") as Map<*, *>) }

    private fun craft(keys: String = testKeyText(), random: (Int) -> ByteArray = { ByteArray(it) { 5 } }) =
        LinkSecurity(SCID, MemoryStore(), KeyFile.parse(keys), random)

    private fun LinkSecurity.run(pdu: ByteArray): ByteArray? {
        val replies = handle(pdu)
        assertNull(lastRefusal, pdu.toHex())
        return replies.singleOrNull()
    }

    /** Uploads and activates session keys. */
    private fun LinkSecurity.load(vararg keys: Pair<Int, ByteArray>, activate: Boolean = true) {
        val iv = ByteArray(12) { 3 }
        run(pdu(0x01, u16(1) + iv + Crypto.gcmSeal(testKey(1), iv, keys.fold(ByteArray(0)) { a, (id, k) -> a + u16(id) + k })))
        if (activate) run(pdu(0x02, keys.fold(ByteArray(0)) { a, (id, _) -> a + u16(id) }))
    }

    private fun pduOf(name: String) = security.list("ep").first { it.name == name }.oct("pdu")

    /** The same create command for another SPI. */
    private fun created(name: String, spi: Int) = pduOf(name).also { u16(spi).copyInto(it, 3) }

    /** SPI [spi] with the key and number of a vector, in service on VC 0. */
    private fun withSa(c: Case, tag: Int, create: String): LinkSecurity = craft().also {
        val spi = c.int("spi")
        it.load(140 to c.oct("key"))
        it.run(created(create, spi))
        it.run(pdu(tag or 0x06, u16(spi) + u16(140) + bytesOf(0, 12)))
        it.association(spi)!!.sequence = c.text("storedCounter").toLong() // the craft lets no command set one near the top
        if (c.has("window")) it.run(pdu(tag or 0x05, u16(spi) + bytesOf(c.int("window").toLong(), 4)))
        it.run(pdu(tag or 0x0B, u16(spi) + bytesOf(channelId(SCID, 0), 4)))
    }

    private fun Case.octets() = oct("primaryHeader") + (if (has("segmentHeader")) oct("segmentHeader") else ByteArray(0)) +
        oct("securityHeader") + oct("protectedData") + oct("securityTrailer")

    @Test
    fun ciphers() {
        for (c in security.list("cmac")) if (c.has("mac")) assertContentEquals(c.oct("mac"), Crypto.cmac(c.oct("key"), c.oct("message")), c.name)
        for (c in security.list("gcm")) {
            val sealed = c.oct("ciphertext") + c.oct("mac")
            assertContentEquals(sealed, Crypto.gcmSeal(c.oct("key"), c.oct("iv"), c.oct("plaintext"), c.oct("aad")), c.name)
            assertContentEquals(c.oct("plaintext"), Crypto.gcmOpen(c.oct("key"), c.oct("iv"), sealed, c.oct("aad")), c.name)
        }
    }

    @Test
    fun trainingKeys() {
        val list = security.list("trainingKeys")
        assertEquals(6, list.size)
        for (c in list) assertContentEquals(c.oct("key"), SpaceLinkConfig.trainingKeys(c.int("scid")).keys.single { it.id == c.int("keyId") }.bytes, c.name)
    }

    @Test
    fun protectedFrames() {
        val skipped = ArrayList<String>()
        for (c in security.list("tcApply")) {
            // The craft takes no frame without a segment header.
            if (!c.has("segmentHeader")) { skipped.add(c.name); continue }
            val map = c.oct("segmentHeader")[0].toInt() and 0x3F
            assertEquals(0, map, "these tests serve MAP 0")
            val got = withSa(c, 0x10, "create-sa-tc").processTc(c.octets())
            assertEquals(FrameStatus.OK, got.status, c.name)
            assertContentEquals(c.oct("data"), got.data, c.name)
        }
        assertEquals(listOf("tc-apply-no-segment-header"), skipped)
        for (c in security.list("tmApply")) {
            val sent = withSa(c, 0x20, "create-sa-tm").applyTm(c.oct("primaryHeader"), c.oct("data"))
            assertContentEquals(c.octets(), sent, c.name)
        }
    }

    @Test
    fun processing() {
        val skipped = ArrayList<String>()
        for (c in security.list("process")) {
            if (c.text("link") != "tc") { skipped.add(c.name); continue }
            val craft = withSa(c, 0x10, "create-sa-tc")
            c.list("steps").forEachIndexed { i, step ->
                val got = craft.processTc(step.octets())
                assertEquals(step.text("status"), got.status.name.lowercase().replace('_', '-'), "${c.name}, step $i")
                assertContentEquals(step.m["data"]?.let { hex(it as String) }, got.data, "${c.name}, step $i")
                assertEquals(step.text("storedAfter").toLong(), craft.association(c.int("spi"))!!.sequence, "${c.name}, step $i")
            }
        }
        assertEquals(listOf("tm-replay-and-window", "tm-damage-moves-nothing"), skipped, "the ground processes telemetry")
    }

    @Test
    fun proceduresOneByOne() {
        val other = arrayOf(140 to testKey(40), 141 to testKey(41))
        fun loaded() = craft().also { it.load(*other) }
        val onVc0 = bytesOf(channelId(SCID, 0), 4)
        fun LinkSecurity.twoEvents() {
            processTc(tcFrame(1, testKey(99), 10))
            handle(hex("31000800"))
        }
        val skipped = ArrayList<String>()
        for (c in security.list("ep")) {
            val p = c.oct("pdu")
            fun answers(command: ByteArray, prepare: LinkSecurity.() -> Unit = {}) =
                assertContentEquals(p, craft().apply(prepare).run(command), c.name)
            when (c.name) {
                "activate-keys" -> craft().let { it.load(*other, activate = false); it.run(p); assertTrue(it.keys.isActive(140) && it.keys.isActive(141)) }
                "deactivate-keys" -> craft().let { it.run(p); assertEquals(KeyState.DEACTIVATED, it.keys[128]!!.state) }
                "verify-keys" -> {
                    val reply = loaded().run(p)!!
                    assertContentEquals(p.copyOfRange(5, 21), Crypto.gcmOpen(testKey(40), reply.copyOfRange(5, 17), reply.copyOfRange(17, 49)))
                }
                // Not in the design's list of procedures.
                "destroy-keys", "key-inventory" -> craft().let { assertEquals(0, it.handle(p).size); assertEquals("procedure not supported", it.lastRefusal) }
                "create-sa-tc" -> craft().let { it.run(p); val sa = it.association(21)!!; assertEquals(listOf(true, 0L, 1024L), listOf(sa.uplink, sa.sequence, sa.window)) }
                "create-sa-tm" -> craft().let { it.run(p); val sa = it.association(22)!!; assertEquals(listOf(false, 0L, 1_048_576L), listOf(sa.uplink, sa.sequence, sa.window)) }
                "rekey-sa-tc" -> loaded().let { it.run(p); val sa = it.association(11)!!; assertEquals(listOf(SaState.KEYED, 140, 0x01020304L), listOf(sa.state, sa.keyId, sa.sequence)) }
                "rekey-sa-tm" -> loaded().let {
                    it.run(pduOf("create-sa-tm")); it.run(p)
                    val sa = it.association(22)!!; assertEquals(listOf(SaState.KEYED, 141, 0x0102030405060708L), listOf(sa.state, sa.keyId, sa.sequence))
                }
                "start-sa-tc" -> loaded().let {
                    it.run(pduOf("rekey-sa-tc")); it.run(p)
                    assertEquals(listOf(channelId(SCID, 0, 0), channelId(SCID, 0, 1)), it.association(11)!!.channels)
                }
                "start-sa-tm" -> loaded().let {
                    it.run(pduOf("create-sa-tm")); it.run(pduOf("rekey-sa-tm")); it.run(p)
                    assertEquals(22, it.applyTm(tmHeader(2), ByteArray(4))!!.uint(6, 2))
                }
                "stop-sa" -> craft().let { it.run(p); assertEquals(SaState.KEYED, it.association(1)!!.state) }
                "expire-sa" -> craft().let { it.run(pdu(0x2E, u16(17))); it.run(p); assertEquals(SaState.UNKEYED, it.association(17)!!.state) }
                "delete-sa" -> craft().let { it.run(pduOf("create-sa-tc")); it.run(p); assertNull(it.association(21)) }
                "set-arsn" -> craft().let { it.run(p); assertEquals(500, it.association(1)!!.sequence) }
                "set-arsn-window" -> craft().let { it.run(p); assertEquals(2048, it.association(1)!!.window) }
                "sa-status" -> assertEquals("9f0018000b01", craft().run(p)!!.toHex())
                "sa-status-reply" -> answers(pduOf("sa-status")) { load(*other); run(pduOf("rekey-sa-tc")); run(pdu(0x1B, u16(11) + onVc0)) }
                "read-arsn" -> assertEquals("900030000100000000", craft().run(p)!!.toHex())
                "read-arsn-reply-tc" -> answers(pduOf("read-arsn")) { run(pduOf("set-arsn")) }
                "read-arsn-reply-tm" -> answers(pdu(0x20, u16(17))) { run(pdu(0x2A, u16(17) + bytesOf(500, 12))) }
                "ping", "log-status", "dump-log", "erase-log", "self-test" -> assertNotNull(craft().run(p), c.name)
                "ping-reply" -> answers(pduOf("ping"))
                "log-status-reply" -> answers(pduOf("log-status")) { twoEvents() }
                "dump-log-reply" -> answers(pduOf("dump-log")) { twoEvents() }
                "erase-log-reply" -> answers(pduOf("erase-log")) { twoEvents() }
                "self-test-reply" -> answers(pduOf("self-test"))
                "reset-alarm" -> craft().let { it.twoEvents(); assertTrue(it.alarm); assertNull(it.run(p)); assertEquals(false, it.alarm) }
                else -> skipped.add(c.name)
            }
        }
        // No inventory, and a failed self-test cannot be brought about from outside.
        assertEquals(listOf("key-inventory-reply", "self-test-reply-failed"), skipped)
    }

    @Test
    fun keyChangeover() {
        val sequences = when (val e = security.m["epSequence"]) { is List<*> -> e.map { Case(it as Map<*, *>) }; else -> listOf(Case(e as Map<*, *>)) }
        for (c in sequences) {
            fun text(k: String) = c.sub(k).text("hex")
            val steps = c.list("steps")
            // Key ID and IV of the reply follow its tag and length.
            val iv = steps.first { it.name == "verify" }.oct("reply").copyOfRange(5, 17)
            val craft = craft(testKeyText().replace(testKey(1).toHex(), text("masterKey")).replace(testKey(128).toHex(), text("sessionKey"))) { iv.copyOf() }
            for (step in steps) {
                val reply = craft.run(step.oct("command"))
                assertEquals(step.m["reply"], reply?.toHex(), step.name)
                for (k in step.list("keys")) assertEquals(k.text("state"), craft.keys[k.int("id")]!!.state.wire, step.name)
                for (s in step.list("sas")) {
                    val spi = s.int("spi"); val sa = craft.association(spi)!!
                    assertEquals(s.text("state"), sa.state.name.lowercase(), "${step.name}, SPI $spi")
                    assertEquals((s.m["keyId"] as Number?)?.toInt(), sa.keyId, "${step.name}, SPI $spi")
                    assertEquals(listOf(s.text("counter").toLong(), s.int("window").toLong()), listOf(sa.sequence, sa.window))
                    assertEquals(s.list("channels").map { channelId(it.int("scid"), it.int("vcid"), it.int("mapId")) }, sa.channels, step.name)
                    assertEquals(s.int("status"), craft.run(pdu(0x1F, u16(spi)))!!.last().toInt(), "${step.name}, status of SPI $spi")
                }
            }
        }
    }

    @Test
    fun securityReports() {
        for (c in security.list("fsr")) {
            val r = c.sub("report"); val craft = craft()
            if (r.flag("alarm")) craft.processTc(tcFrame(1, testKey(99), 1))
            val spi = r.int("lastSpi"); val number = r.int("lastSequence").toLong()
            if (r.flag("badSequence")) craft.run(pdu(0x1A, u16(spi) + bytesOf(number, 12)))
            craft.processTc(tcFrame(spi, testKey(if (r.flag("badMac")) 99 else 128), number))
            assertContentEquals(c.oct("ocf"), craft.fsr(), c.name)
        }
    }
}
