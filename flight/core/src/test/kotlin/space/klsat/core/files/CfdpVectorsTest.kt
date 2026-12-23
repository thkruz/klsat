package space.klsat.core.files

import space.klsat.core.Json
import space.klsat.core.link.hex
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** The shared cases of protocol/vectors/cfdp.json: every PDU, checksum and the sending side of every exchange. */
class CfdpVectorsTest {
    private fun file(): Map<*, *> {
        var dir: File? = File("").absoluteFile
        while (dir != null && !File(dir, "protocol/vectors").isDirectory) dir = dir.parentFile
        return Json.parse(File(assertNotNull(dir), "protocol/vectors/cfdp.json").readText()) as Map<*, *>
    }

    private fun list(v: Any?) = ((v ?: emptyList<Any>()) as List<*>).map { it as Map<*, *> }
    private fun Map<*, *>.text(k: String) = get(k) as String
    private fun Map<*, *>.long(k: String) = (get(k) as Number).toLong()
    private fun Map<*, *>.int(k: String) = long(k).toInt()
    private fun Map<*, *>.flag(k: String) = get(k) == true
    private fun id(s: String) = s.toULong().toLong()
    private fun show(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

    private fun body(f: Map<*, *>): PduBody {
        val location = (f["faultLocation"] as String?)?.let { id(it) }
        return when (f.text("type")) {
            "metadata" -> PduBody.Metadata(
                f.long("fileSize"), f.text("sourceName").toByteArray(), f.text("destinationName").toByteArray(),
                f.flag("closureRequested"), f.int("checksumType"),
                list(f["options"]).map { Tlv(it.int("type"), hex(it.text("value"))) },
            )
            "fileData" -> {
                @Suppress("UNCHECKED_CAST")
                val segment = f["segmentMetadata"] as Map<*, *>?
                PduBody.FileData(
                    f.long("offset"), hex(f.text("data")), recordState = segment?.int("recordState"),
                    segmentMetadata = segment?.let { hex(it.text("metadata")) } ?: ByteArray(0),
                )
            }
            "eof" -> PduBody.Eof(f.int("condition"), f.long("checksum"), f.long("fileSize"), location)
            "finished" -> PduBody.Finished(
                f.int("condition"), f.text("delivery") == "incomplete",
                listOf("discarded", "rejected", "retained", "unreported").indexOf(f.text("fileStatus")),
                // Each is a TLV; the type is always filestore response.
                list(f["filestoreResponses"]).map { assertEquals(TlvType.FILESTORE_RESPONSE, it.int("type")); hex(it.text("value")) }, location,
            )
            "ack" -> PduBody.Ack(
                if (f.text("directive") == "eof") Directive.EOF else Directive.FINISHED, f.int("condition"),
                listOf("undefined", "active", "terminated", "unrecognized").indexOf(f.text("status")),
            )
            "nak" -> {
                val scope = f["scope"] as Map<*, *>
                PduBody.Nak(scope.long("start"), scope.long("end"), list(f["requests"]).map { SegmentRequest(it.long("start"), it.long("end")) })
            }
            "prompt" -> PduBody.Prompt(f.text("response") == "keepAlive")
            "keepAlive" -> PduBody.KeepAlive(f.long("progress"))
            else -> error("unknown type " + f.text("type"))
        }
    }

    private fun header(f: Map<*, *>) = PduHeader(
        id(f.text("sourceId")), id(f.text("sequenceNumber")), id(f.text("destinationId")),
        f.text("direction") == "toSender", f.text("mode") == "unacknowledged", f.flag("crc"), f.flag("largeFile"),
        f.flag("segmentationControl"), f.int("entityIdLength"), f.int("sequenceLength"),
    )

    private fun describe(p: Pdu) = p.header.toString() + " " + when (val b = p.body) {
        is PduBody.Metadata -> "metadata ${b.fileSize} ${show(b.sourceName)} ${show(b.destinationName)} ${b.closureRequested} " +
            "${b.checksumType} ${b.options.map { "${it.type}:${show(it.value)}" }}"
        is PduBody.FileData -> "data ${b.offset} ${show(b.data.copyOfRange(b.from, b.from + b.length))} ${b.recordState} ${show(b.segmentMetadata)}"
        is PduBody.Eof -> "eof ${b.condition} ${b.checksum} ${b.fileSize} ${b.faultLocation}"
        is PduBody.Finished -> "finished ${b.condition} ${b.incomplete} ${b.fileStatus} ${b.filestoreResponses.map(::show)} ${b.faultLocation}"
        is PduBody.Ack -> "ack ${b.directive} ${b.condition} ${b.status}"
        is PduBody.Nak -> "nak ${b.scopeStart} ${b.scopeEnd} ${b.requests}"
        is PduBody.Prompt -> "prompt ${b.keepAlive}"
        is PduBody.KeepAlive -> "keepAlive ${b.progress}"
    }

    @Test
    fun pdus() {
        for (c in list(file()["pdus"])) {
            val name = c.text("name")
            val f = c["fields"] as Map<*, *>
            val bytes = hex(c.text("bytes"))
            val built = Pdu(header(f), body(f))
            assertEquals(c.text("bytes"), show(built.encode()), name)
            val decoded = assertNotNull(Pdu.decode(bytes), name)
            assertEquals(describe(built), describe(decoded), name)
            assertContentEquals(bytes, decoded.encode(), name)
            for (n in 0 until bytes.size) assertNull(Pdu.decode(bytes.copyOf(n)), "$name cut to $n")
        }
    }

    @Test
    fun checksums() {
        for (c in list(file()["checksums"])) {
            val sum = ModularChecksum()
            if (c.int("type") == ChecksumType.MODULAR) for (s in list(c["segments"])) sum.add(s.long("offset"), hex(s.text("data")))
            assertEquals(c.text("checksum"), "%08x".format(sum.value), c.text("name"))
        }
    }

    @Test
    fun refused() { for (c in list(file()["refused"])) assertNull(Pdu.decode(hex(c.text("bytes"))), c.text("name")) }

    @Test
    fun exchanges() {
        var run = 0
        for (e in list(file()["exchanges"])) {
            val name = e.text("name")
            // The craft sends class 2, and class 1 without closure only: it has no check timer for a Finished.
            if (name == "class 1 with closure") continue
            run++
            val pdus = list(e["pdus"])
            val data = hex(e.text("file"))
            val actions = list(e["actions"]).filter { it.text("by") == "sender" }
            val first = assertNotNull(Pdu.decode(hex(pdus.first().text("bytes"))))
            val meta = first.body as PduBody.Metadata
            val sender = Sender(
                first.header.sourceId, first.header.destinationId, first.header.sequence, String(meta.sourceName),
                String(meta.destinationName), BytesSource(data), meta.options,
                config = SenderConfig(segmentSize = e.int("segmentSize")),
            )
            sender.tick(0)
            for (t in 100L..pdus.last().long("ms") step 100) {
                for (a in actions) if (a.long("ms") == t) {
                    if (a.text("action") == "cancel") sender.cancel(t) else sender.prompt(a.text("response") == "keepAlive")
                }
                val expected = pdus.filter { it.long("ms") == t && it.text("from") == "sender" }.map { it.text("bytes") }
                assertEquals(expected.singleOrNull(), sender.nextPdu(t)?.let(::show), "$name at $t")
                for (p in pdus) if (p.long("ms") == t && p.text("from") == "receiver" && !p.flag("lost")) {
                    // `received` is there when the link changed the octets on the way.
                    assertEquals(true, sender.receive(hex((p["received"] ?: p["bytes"]) as String), t), "$name at $t")
                }
            }
            // Not every exchange delivers the file: a cancel from either end, a checksum that fails.
            val outcome = when {
                name.startsWith("cancel from") -> SenderState.CANCELED
                name.startsWith("checksum failure") -> SenderState.FAILED
                else -> SenderState.COMPLETED
            }
            assertEquals(outcome, sender.state, name)
        }
        assertEquals(list(file()["exchanges"]).size - 1, run)
    }
}
